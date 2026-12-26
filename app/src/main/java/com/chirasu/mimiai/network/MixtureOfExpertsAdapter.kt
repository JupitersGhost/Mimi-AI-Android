package com.chirasu.mimiai.network

import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Ultimate Phase 2: Mixture of Experts (MoE) Architecture
 * Sends the request to the fast high-speed nodes:
 * - GTX 1080 Ti (100.64.99.24)
 * - RX 640 (100.64.99.7)
 * - ROG Ally (100.64.99.17)
 * - Pixel Onboard Gemini Nano (Tensor TPU)
 *
 * Gathers their individual outcomes, and has Mimi (O1-000) synthesize the final truth.
 * Gracefully falls back to Gemini Nano if Tailnet nodes are offline.
 */
class MixtureOfExpertsAdapter(private val router: InferenceRouter) : InferenceAdapter {

    private val fastExpertIds = setOf(
        BuiltIns.ROUTE_W5500_RX470,
        BuiltIns.ROUTE_GTX,
        BuiltIns.ROUTE_RX640,
        BuiltIns.ROUTE_ROG,
        BuiltIns.ROUTE_LOCAL_GGUF,
        BuiltIns.ROUTE_ONBOARD
    )

    override suspend fun stream(
        request: GenerationRequest,
        onDelta: suspend (String) -> Unit
    ): GenerationResult = withContext(Dispatchers.IO) {
        val allRoutes = AppGraph.db.routeDao().observeAll().first()
        val statuses = AppGraph.routeMonitor.statuses.value
        val hasLocalGguf = AppGraph.localGguf.resolveModelFile(null) != null
        val isLocalGgufRunning = AppGraph.localGguf.engineStatus.value.state == LocalGgufManager.EngineState.RUNNING

        // 1. Filter to our fast experts that are enabled
        val candidateExperts = allRoutes.filter { it.isEnabled && it.id in fastExpertIds }

        // 2. Select only those that are currently ONLINE (or ONBOARD if AICore is online / warm LOCAL_GGUF)
        // If Local GGUF is cold (not yet in RAM), don't block the parallel MoE 7s timeout on cold startup;
        // only query Local GGUF if it's already running in RAM, or as offline fallback.
        val onlineExperts = candidateExperts.filter { route ->
            when (route.id) {
                BuiltIns.ROUTE_ONBOARD -> statuses[route.id] == RouteMonitor.Status.ONLINE
                BuiltIns.ROUTE_LOCAL_GGUF -> isLocalGgufRunning
                else -> statuses[route.id] == RouteMonitor.Status.ONLINE
            }
        }

        val localGgufRoute = allRoutes.firstOrNull { it.id == BuiltIns.ROUTE_LOCAL_GGUF && it.isEnabled && hasLocalGguf }
        val onboardRoute = allRoutes.firstOrNull {
            it.id == BuiltIns.ROUTE_ONBOARD && it.isEnabled && statuses[it.id] == RouteMonitor.Status.ONLINE
        }
        val offlinePrimary = localGgufRoute ?: onboardRoute

        // Fallback: If no experts are online, fallback to Local GGUF or Gemini Nano
        if (onlineExperts.isEmpty()) {
            if (offlinePrimary != null) {
                onDelta("✧ [MoE] Network nodes offline. Falling back to ${offlinePrimary.displayName}...\n\n")
                val fallbackReq = request.copy(route = offlinePrimary, model = offlinePrimary.model)
                return@withContext router.adapter(offlinePrimary).stream(fallbackReq, onDelta)
            } else {
                val err = "✧ [MoE] No active inference nodes available."
                onDelta(err)
                return@withContext GenerationResult(err, "MoE-Fallback")
            }
        }

        // Single-node fast path: If only one local node is available, run directly with zero overhead
        if (onlineExperts.size == 1 && (onlineExperts.first().id == BuiltIns.ROUTE_ONBOARD || onlineExperts.first().id == BuiltIns.ROUTE_LOCAL_GGUF)) {
            val singleLocal = onlineExperts.first()
            val singleReq = request.copy(route = singleLocal, model = singleLocal.model)
            return@withContext router.adapter(singleLocal).stream(singleReq, onDelta)
        }

        val onlineNames = onlineExperts.map { it.displayName }
        val namesPayload = onlineNames.joinToString(",")
        onDelta("[MOE:POLLING:$namesPayload]\n")

        // 3. Dispatch concurrently to all active experts with per-expert route settings
        val deferredResults = onlineExperts.map { expertRoute ->
            async {
                val expertReq = request.copy(
                    route = expertRoute,
                    model = expertRoute.model,
                    maxTokens = minOf(request.maxTokens, 360)
                )
                val adapter = router.adapter(expertRoute)
                val res = withTimeoutOrNull(25_000L) {
                    runCatching { adapter.complete(expertReq) }.getOrNull()
                }
                expertRoute to res
            }
        }

        val results = deferredResults.awaitAll()
        val validResults = results.filter { it.second != null && it.second?.text?.isNotBlank() == true }

        // If all remote nodes failed/timed out, fall back to offlinePrimary (Local GGUF or Gemini Nano)
        if (validResults.isEmpty()) {
            if (offlinePrimary != null) {
                onDelta("✧ [MoE] Tailnet experts timed out. Falling back to ${offlinePrimary.displayName}...\n\n")
                val fallbackReq = request.copy(route = offlinePrimary, model = offlinePrimary.model)
                return@withContext router.adapter(offlinePrimary).stream(fallbackReq, onDelta)
            }
            val err = "✧ [MoE] All experts failed to respond."
            onDelta(err)
            return@withContext GenerationResult(err, "MoE-Fallback")
        }

        // If only 1 node answered, return its answer directly
        if (validResults.size == 1) {
            val (singleRoute, singleRes) = validResults.first()
            val text = singleRes?.text.orEmpty()
            onDelta(text)
            return@withContext GenerationResult(text, singleRoute.displayName)
        }

        onDelta("[MOE:SYNTHESIZING:${validResults.size}:$namesPayload]\n")

        // 4. Construct Synthesis Prompt preserving active character identity, telemetry & memories
        val userQuestion = request.messages.lastOrNull()?.content.orEmpty()
        val synthesisBuilder = StringBuilder()
        synthesisBuilder.append("Your Headscale nodes analyzed this message from Senpai:\n")
        synthesisBuilder.append("\"$userQuestion\"\n\n")
        synthesisBuilder.append("Node Findings:\n")

        validResults.forEach { (route, res) ->
            synthesisBuilder.append("--- Node: ${route.displayName} (${route.model}) ---\n")
            synthesisBuilder.append("${res?.text?.trim()}\n\n")
        }

        synthesisBuilder.append("Task: Review and synthesize these findings into the single definitive answer. Filter noise, resolve any contradictions, and reply in your authentic voice (never mention internal node synthesis unless asked).")

        // 5. Pick the most powerful available online route for synthesis (32B W5500+RX470 -> 14B 1080 Ti -> ROG -> RX640)
        val synthesiserRoute = onlineExperts.firstOrNull { it.id == BuiltIns.ROUTE_W5500_RX470 && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: onlineExperts.firstOrNull { it.id == BuiltIns.ROUTE_GTX && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: onlineExperts.firstOrNull { it.id == BuiltIns.ROUTE_ROG && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: onlineExperts.firstOrNull { it.id == BuiltIns.ROUTE_RX640 && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: localGgufRoute
            ?: onboardRoute
            ?: onlineExperts.first()

        val synthesisMessages = buildList {
            if (request.messages.size > 1) {
                addAll(request.messages.dropLast(1))
            }
            add(AiMessage("user", synthesisBuilder.toString()))
        }

        val synthesisRequest = GenerationRequest(
            route = synthesiserRoute,
            model = synthesiserRoute.model,
            systemPrompt = request.systemPrompt.ifBlank { BuiltIns.MIMI_CORE },
            messages = synthesisMessages,
            temperature = request.temperature.coerceIn(0.3, 0.8),
            topP = request.topP,
            maxTokens = request.maxTokens,
            effort = request.effort,
            contextWindow = request.contextWindow,
        )

        val synthPrefix = "[MOE:SYNTHESIZED:${validResults.size}:$namesPayload]\n"
        var synthStreamed = ""
        val synthAdapter = router.adapter(synthesiserRoute)
        val result = synthAdapter.stream(synthesisRequest) { delta ->
            synthStreamed = delta
            onDelta(synthPrefix + delta)
        }
        val finalSynthesized = result.text.ifBlank { synthStreamed }
        return@withContext GenerationResult(synthPrefix + finalSynthesized, synthesiserRoute.displayName)
    }


    override suspend fun complete(request: GenerationRequest): GenerationResult = withContext(Dispatchers.IO) {
        // Fast path for background utilities (SearchPlanner, etc.)
        val allRoutes = AppGraph.db.routeDao().observeAll().first()
        val statuses = AppGraph.routeMonitor.statuses.value

        val targetRoute = allRoutes.firstOrNull {
            it.id == BuiltIns.ROUTE_ONBOARD && it.isEnabled && statuses[it.id] == RouteMonitor.Status.ONLINE
        }
            ?: allRoutes.firstOrNull { it.id == BuiltIns.ROUTE_GTX && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: allRoutes.firstOrNull { it.id in fastExpertIds && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: allRoutes.firstOrNull { it.isEnabled && it.backendType != "AUTO" && statuses[it.id] == RouteMonitor.Status.ONLINE }
            ?: allRoutes.firstOrNull { it.isEnabled && it.backendType == "LOCAL_GGUF" }
            ?: return@withContext GenerationResult("No route available", "MoE-Fallback")

        val targetReq = request.copy(route = targetRoute, model = targetRoute.model)
        router.adapter(targetRoute).complete(targetReq)
    }

    override suspend fun health(route: RouteEntity): HealthResult {
        val allRoutes = runCatching { AppGraph.db.routeDao().getAll() }.getOrDefault(emptyList())
        val statuses = AppGraph.routeMonitor.statuses.value
        val details = AppGraph.routeMonitor.details.value
        val bestCtx = allRoutes
            .filter { it.isEnabled && it.id in fastExpertIds && statuses[it.id] == RouteMonitor.Status.ONLINE }
            .mapNotNull { it.contextWindow ?: details[it.id]?.contextTokens }
            .maxOrNull()
        return HealthResult(
            reachable = true,
            latencyMs = 1L,
            detail = "Mixture of Experts Router Active (GTX, RX640, ROG, ${DevicePlatform.npuShortName})",
            models = listOf("moe-auto"),
            contextTokens = bestCtx,
        )
    }
}
