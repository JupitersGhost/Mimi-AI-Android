package com.chirasu.mimiai.network

/**
 * Decides whether a given message actually warrants a web search.
 *
 * The chat's search chip is a *permission*, not a trigger — arming it shouldn't mean every "hey"
 * burns a search and several hundred tokens of a 4096-token context. This mirrors how a person
 * decides: search when asked to, or when the question is about something current/factual that
 * can't be answered from what you already know.
 *
 * Deliberately conservative. A missed search costs one "search that for me"; a false positive
 * costs latency, context budget, and a reply anchored to irrelevant pages.
 */
object SearchIntent {

    /**
     * How confident the cheap keyword pass is. [MAYBE] hands the decision to [SearchPlanner],
     * which is the only thing that can tell "how much water at 225lbs" (general knowledge) from
     * "what's the price at 225 lbs of copper" (needs the web).
     */
    enum class Certainty { NO, MAYBE, DEFINITE }

    data class Decision(
        val shouldSearch: Boolean,
        val query: String = "",
        val reason: String = "",
        val certainty: Certainty = if (shouldSearch) Certainty.DEFINITE else Certainty.NO,
    )

    /**
     * Explicit instructions — always search, and strip the command out of the query.
     * Longest forms first so "check online for X" strips more than "check online".
     */
    private val EXPLICIT = listOf(
        "search online for", "search the web for", "search online", "search the web",
        "search for", "web search for", "web search", "search up",
        "look up", "look this up", "look that up", "look it up",
        "look online for", "look online", "look on the web",
        // "check online" was the miss that made a live test fail: an entirely natural way
        // to ask, and nothing in the list came close to matching it.
        "check online for", "check online", "check the web for", "check the web",
        "check the internet for", "check the internet", "check internet",
        "google for", "google", "find online", "find on the web", "find out about",
        "on the internet", "on the web", "check out",
        // Deliberately no bare "search": it false-fires on "binary search",
        // "search the array", "search my memories".
    )

    /** Lead-ins left behind after stripping a command ("check online ABOUT the pixel"). */
    private val CONNECTORS = listOf("about", "for", "on", "regarding", "into", "if", "whether", "re")

    /** Things that can't be answered from static knowledge. */
    private val RECENCY = listOf(
        "latest", "newest", "current", "currently", "today", "tonight", "yesterday",
        "this week", "this month", "this year", "right now", "as of", "recently",
        "just released", "release date", "released yet", "news", "headline",
        "changelog", "up to date", "still supported", "deprecated",
        // Forward-looking asks are just as unanswerable from training data as recent ones.
        "upcoming", "rumor", "rumour", "rumored", "leak", "leaked", "announced",
        "announcement", "coming out", "come out", "next gen", "new version",
        "just launched", "this year's", "what's new",
    )

    /** Lookup-shaped asks where a page beats a guess. */
    private val LOOKUP = listOf(
        "who won", "what is the price", "how much does", "how much is", "score",
        "weather", "forecast", "stock", "version of", "documentation for", "docs for",
        "official site", "who is", "what happened", "near me", "in my area",
        "open now", "hours for", "reviews of", "best place",
    )

    /** Imperatives that read as "go find this out for me". */
    private val FETCH_VERBS = listOf(
        "check ", "find ", "tell me about", "what's new", "whats new", "any news",
        "catch me up", "fill me in",
    )

    private val SUPPRESS = listOf(
        "don't search", "dont search", "no search", "without searching", "from memory",
    )

    /** "how are you today" shouldn't burn a search on the word "today". */
    private val GREETINGS = listOf(
        "how are you", "how're you", "how are ya", "how's it going", "hows it going",
        "good morning", "good evening", "good night", "how was your",
    )

    fun decide(rawMessage: String): Decision {
        val message = rawMessage.trim()
        if (message.length < 4) return Decision(false)
        // Code pasted in is almost never a web query.
        if (message.contains("```")) return Decision(false)

        val lower = message.lowercase()

        if (SUPPRESS.any { lower.contains(it) }) {
            return Decision(false, reason = "explicitly told not to")
        }
        if (GREETINGS.any { lower.contains(it) }) return Decision(false, reason = "greeting")

        // A pasted URL is an explicit request to look at that page.
        Regex("https?://\\S+").find(message)?.let {
            return Decision(true, it.value, "link provided")
        }

        // Longest matching phrase wins, so "check online for X" doesn't strip only "check online".
        EXPLICIT.filter { lower.contains(it) }.maxByOrNull { it.length }?.let { phrase ->
            val idx = lower.indexOf(phrase)
            var tail = message.substring(idx + phrase.length)
                .trimStart(' ', ':', ',', '-', '"', '\'', '!')
                .trim()
            // Drop a dangling connector: "check online about the pixel" -> "the pixel".
            CONNECTORS.firstOrNull { tail.lowercase().startsWith("$it ") }?.let {
                tail = tail.substring(it.length).trim()
            }
            val query = tail.ifBlank {
                // "look it up" style — no tail, so use the message minus the command.
                message.replaceFirst(Regex("(?i)" + Regex.escape(phrase)), " ")
                    .replace(Regex("\\s+"), " ").trim()
            }
            // "look it up" / "search that" carry no query of their own. Still a search — the
            // caller substitutes the previous user message as the subject.
            return if (query.length >= 2) Decision(true, query, "asked to search")
            else Decision(true, "", "asked to search (uses previous message)")
        }

        val isQuestion = message.endsWith("?") ||
            Regex("^(who|what|when|where|why|how|which|is|are|does|do|did|can|will)\\b")
                .containsMatchIn(lower)
        val isFetchRequest = FETCH_VERBS.any { lower.contains(it) }

        val recency = RECENCY.count { lower.contains(it) }
        val lookup = LOOKUP.count { lower.contains(it) }

        // Anything that could plausibly need the web is handed to the planner rather than
        // decided here. Keywords can't tell a general-knowledge question from a live-data one.
        return when {
            recency > 0 || lookup > 0 ->
                Decision(true, message, "may need current information", Certainty.MAYBE)
            isQuestion || isFetchRequest ->
                Decision(true, message, "question", Certainty.MAYBE)
            else -> Decision(false, certainty = Certainty.NO)
        }
    }
}
