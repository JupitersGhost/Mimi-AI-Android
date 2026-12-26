package com.chirasu.mimiai.network

import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.data.canText
import okhttp3.OkHttpClient

class InferenceRouter(
    client: OkHttpClient,
    localGgufManager: LocalGgufManager,
) {
    private val llama = LlamaCppAdapter(client)
    private val ollama = OllamaAdapter(client)
    private val onboard = OnboardAdapter()
    private val localGguf = LocalGgufAdapter(localGgufManager, llama)
    private val moe = MixtureOfExpertsAdapter(this)
    private val smartAuto = SmartAutoAdapter(this)

    val onboardAdapter: OnboardAdapter get() = onboard
    val localGgufAdapter: LocalGgufAdapter get() = localGguf

    fun adapter(route: RouteEntity): InferenceAdapter = when (route.backendType) {
        "OLLAMA" -> ollama
        "LLAMA_CPP" -> llama
        "ONBOARD" -> onboard
        "LOCAL_GGUF" -> localGguf
        "AUTO" -> moe
        "SMART_AUTO" -> smartAuto
        else -> error("Backend ${route.backendType} is not available")
    }

    suspend fun health(route: RouteEntity): HealthResult {
        if (!route.isEnabled) {
            return HealthResult(false, detail = "Route disabled")
        }
        return adapter(route).health(route)
    }

    /**
     * Fallback adapter for `SMART_AUTO` when invoked directly outside [ChatGenerationService]
     * (e.g. from RouteMonitor, SearchPlanner, or SummaryEngine).
     */
    private class SmartAutoAdapter(private val router: InferenceRouter) : InferenceAdapter {
        private suspend fun pickConcrete(request: GenerationRequest): RouteEntity {
            val routes = AppGraph.db.routeDao().getAll()
            val statuses = AppGraph.routeMonitor.statuses.value
            val details = AppGraph.routeMonitor.details.value
            val prompt = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            val hasGguf = AppGraph.localGguf.resolveModelFile(null) != null
            return SmartRouteSelector.selectBestRoute(
                prompt = prompt,
                effortRequested = request.effort,
                routes = routes,
                statuses = statuses,
                details = details,
                hasLocalGgufModel = hasGguf,
            )?.route ?: error("No enabled compute node available for Smart Auto")
        }

        override suspend fun stream(
            request: GenerationRequest,
            onDelta: suspend (String) -> Unit,
        ): GenerationResult {
            val chosen = pickConcrete(request)
            return router.adapter(chosen).stream(request.copy(route = chosen, model = chosen.model), onDelta)
        }

        override suspend fun complete(request: GenerationRequest): GenerationResult {
            val chosen = pickConcrete(request)
            return router.adapter(chosen).complete(request.copy(route = chosen, model = chosen.model))
        }

        override suspend fun health(route: RouteEntity): HealthResult {
            val allRoutes = runCatching { AppGraph.db.routeDao().getAll() }.getOrDefault(emptyList())
            val statuses = AppGraph.routeMonitor.statuses.value
            val details = AppGraph.routeMonitor.details.value
            val concrete = allRoutes.filter {
                it.isEnabled && it.canText && it.backendType != "AUTO" && it.backendType != "SMART_AUTO"
            }
            val online = concrete.filter { statuses[it.id] == RouteMonitor.Status.ONLINE }
            val bestCtx = online.mapNotNull { it.contextWindow ?: details[it.id]?.contextTokens }.maxOrNull()
            val hasLocal = concrete.any { it.backendType == "LOCAL_GGUF" || it.backendType == "ONBOARD" }
            val reachable = online.isNotEmpty() || hasLocal
            val detail = when {
                online.isNotEmpty() -> "Smart Auto • ${online.size} online (${online.take(3).joinToString(", ") { it.displayName }})"
                hasLocal -> "Smart Auto • Ready (On-Device fallback)"
                else -> "Smart Auto • No nodes online"
            }
            return HealthResult(
                reachable = reachable,
                latencyMs = online.mapNotNull { details[it.id]?.latencyMs }.minOrNull() ?: 1L,
                detail = detail,
                models = listOf("smart-auto"),
                contextTokens = bestCtx,
                supportsThinking = online.any { details[it.id]?.supportsThinking == true },
            )
        }
    }
}
