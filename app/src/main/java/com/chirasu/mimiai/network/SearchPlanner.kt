package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.RouteEntity

/**
 * Decides whether a message actually needs the web, and writes the search query.
 *
 * Keyword matching can only see the words, not the need. "how much water should a man like me at
 * 6'0 225lbs drink?" is answerable from general knowledge, and passing it verbatim to a search
 * engine returns BMI calculators — the numbers dominate the query. So the model that's about to
 * answer makes the call and writes a proper keyword query first.
 *
 * One short, deterministic completion (48 tokens, temperature 0) on the same route that will
 * handle the reply. Any failure falls back to the heuristic rather than blocking the message.
 */
class SearchPlanner(private val router: InferenceRouter) {

    data class Plan(val shouldSearch: Boolean, val query: String)

    private val system = """
You decide whether answering the user's latest message requires a web search, and if so you write the search query.

Answer NO when the message can be answered from stable general knowledge: science, medicine and health guidelines, maths, definitions, how something works, cooking, advice, opinions, coding help, or ordinary conversation. Personal details in the message (height, weight, location, mood) are context for the answer, not things to search for.

Answer SEARCH when the answer depends on facts that change or that you could not know: news, current events, prices, stock, weather, sports results, product releases, version numbers, schedules, opening hours, specific named businesses or people, or anything the user explicitly told you to look up.

When you answer SEARCH, write what an expert would actually type into a search engine. Keywords, not a sentence. Drop pronouns, politeness and personal details that aren't searchable. Keep names, products and places.

Reply with exactly one line and nothing else:
NO
or
SEARCH: <query>

Examples:
how much water should a man like me at 6'0 225lbs drink?
NO
explain how flash attention works
NO
hey check online about the upcoming pixel phone!
SEARCH: upcoming Google Pixel phone rumors specs
search for the newest guitars coming out from Schecter as of today's date
SEARCH: Schecter new guitar models
what restaurants are open right now near ashwaubenon
SEARCH: restaurants open now Ashwaubenon Wisconsin
is it going to rain tomorrow
SEARCH: weather forecast tomorrow
    """.trimIndent()

    /**
     * @param forced when the user explicitly asked to search — the planner then only rewrites the
     *   query and is never allowed to answer NO.
     */
    suspend fun plan(
        route: RouteEntity,
        model: String,
        message: String,
        recentContext: List<AiMessage>,
        forced: Boolean,
        fallbackQuery: String,
    ): Plan {
        val context = recentContext.takeLast(2).joinToString("\n") {
            "${it.role}: ${it.content.take(200)}"
        }
        val userBlock = buildString {
            if (context.isNotBlank()) append("Recent conversation:\n").append(context).append("\n\n")
            append("Latest message:\n").append(message)
            if (forced) append("\n\n(The user explicitly asked you to search. Answer SEARCH.)")
        }

        val plannerRoute = if (route.backendType == "AUTO") {
            val allRoutes = runCatching { com.chirasu.mimiai.AppGraph.db.routeDao().getAll() }.getOrDefault(emptyList())
            val statuses = com.chirasu.mimiai.AppGraph.routeMonitor.statuses.value
            allRoutes.firstOrNull {
                it.id == com.chirasu.mimiai.data.BuiltIns.ROUTE_ONBOARD &&
                    it.isEnabled &&
                    statuses[it.id] == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE
            }
                ?: allRoutes.firstOrNull { statuses[it.id] == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE && it.backendType != "AUTO" }
                ?: route
        } else route
        val plannerModel = if (plannerRoute.id == route.id) model else plannerRoute.model

        val raw = runCatching {
            router.adapter(plannerRoute).complete(
                GenerationRequest(
                    route = plannerRoute,
                    model = plannerModel,
                    systemPrompt = system,
                    messages = listOf(AiMessage("user", userBlock)),
                    temperature = 0.0,
                    topP = 1.0,
                    maxTokens = 48,
                    effort = false,
                    contextWindow = TokenBudget.DEFAULT_WINDOW,
                )
            ).text
        }.getOrNull()

        if (raw.isNullOrBlank()) {
            // Planner unavailable: honour an explicit request, otherwise don't guess.
            return Plan(forced, if (forced) fallbackQuery else "")
        }

        val line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

        return when {
            line.startsWith("SEARCH:", ignoreCase = true) -> {
                val q = line.substringAfter(':').trim().trim('"')
                if (q.length >= 2) Plan(true, q) else Plan(forced, fallbackQuery)
            }
            line.equals("NO", ignoreCase = true) || line.startsWith("NO", ignoreCase = true) ->
                if (forced) Plan(true, fallbackQuery) else Plan(false, "")
            // Unparseable: a model that ignored the format shouldn't silently suppress a search
            // the user explicitly asked for.
            else -> Plan(forced, if (forced) fallbackQuery else "")
        }
    }
}
