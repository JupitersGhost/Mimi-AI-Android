package com.chirasu.mimiai.network

/**
 * Shared token accounting.
 *
 * Every character — built-in or custom — and every backend goes through this. There is no
 * per-character special casing anywhere: the only inputs are the text itself and the window the
 * server reported. A new device with a different context size needs no code change.
 *
 * The estimate is a chars/4 heuristic. It is deliberately conservative rather than exact; a real
 * tokenizer would be precise but would have to match whichever model the server happens to have
 * loaded, which the app has no way to know.
 */
object TokenBudget {

    /** Assumed when a backend doesn't report its window (Ollama, or /props unavailable). */
    const val DEFAULT_WINDOW = 4096

    /** Headroom for chat-template scaffolding, BOS/EOS, and estimate error. */
    const val SAFETY_MARGIN = 160

    /** Never leave the model less room than this to answer in. */
    const val MIN_OUTPUT = 256

    /** Thinking needs a bigger allowance, but only as much as the window can actually spare. */
    const val EFFORT_TARGET_OUTPUT = 1536

    /** Ceiling on the share of usable space that output may claim. */
    private const val MAX_OUTPUT_SHARE = 0.60

    /** Conversation history is protected down to this share of what's left. */
    private const val HISTORY_FLOOR_SHARE = 0.35

    fun estimate(text: String): Int = if (text.isEmpty()) 0 else (text.length + 3) / 4

    data class Allocation(
        val window: Int,
        val windowKnown: Boolean,
        val identityTokens: Int,
        val outputTokens: Int,
        /** Space for memories, summary, search results and history combined. */
        val contextTokens: Int,
        /** Lower bound reserved for history before optional blocks are filled. */
        val historyFloor: Int,
        /** True when identity alone crowds out a healthy reply. */
        val strained: Boolean,
    )

    /**
     * Splits a window between the character's identity (never trimmed), the reply, and everything
     * optional. Identity wins because a character that forgets who she is has failed at the one
     * thing the app exists to do.
     */
    fun allocate(
        windowTokens: Int?,
        identityTokens: Int,
        configuredOutput: Int,
        effort: Boolean,
    ): Allocation {
        val window = windowTokens?.takeIf { it > 0 } ?: DEFAULT_WINDOW
        val usable = window - identityTokens - SAFETY_MARGIN

        if (usable < MIN_OUTPUT) {
            // Identity alone nearly fills the window. Answer anyway, with nothing optional.
            return Allocation(
                window = window,
                windowKnown = windowTokens != null,
                identityTokens = identityTokens,
                outputTokens = MIN_OUTPUT,
                contextTokens = 0,
                historyFloor = 0,
                strained = true,
            )
        }

        val desired = if (effort) maxOf(configuredOutput, EFFORT_TARGET_OUTPUT) else configuredOutput
        val outputCeiling = maxOf(MIN_OUTPUT, (usable * MAX_OUTPUT_SHARE).toInt())
        val output = desired.coerceIn(MIN_OUTPUT, outputCeiling)
        val context = (usable - output).coerceAtLeast(0)

        return Allocation(
            window = window,
            windowKnown = windowTokens != null,
            identityTokens = identityTokens,
            outputTokens = output,
            contextTokens = context,
            historyFloor = (context * HISTORY_FLOOR_SHARE).toInt(),
            strained = effort && output < EFFORT_TARGET_OUTPUT,
        )
    }

    /** Formats token counts compactly for mobile HUDs: e.g. `850`, `4.2K`, `32K`, `128K`. */
    fun formatCompact(tokens: Int): String {
        val t = tokens.coerceAtLeast(0)
        return when {
            t < 1_000 -> "$t"
            t % 1_024 == 0 && t >= 4_096 -> "${t / 1_024}K"
            t >= 10_000 -> "${t / 1_000}K"
            else -> String.format(java.util.Locale.US, "%.1fK", t / 1_000.0).removeSuffix(".0K") +
                if (String.format(java.util.Locale.US, "%.1fK", t / 1_000.0).endsWith(".0K")) "K" else ""
        }
    }

    /** Exact window resolution metadata for the live per-device chat context counter. */
    data class ResolvedDeviceWindow(
        val concreteRoute: com.chirasu.mimiai.data.RouteEntity?,
        val windowTokens: Int,
        val windowKnown: Boolean,
        val sourceLabel: String,
        val deviceLabel: String,
        val isFailover: Boolean = false,
        val rangeLabel: String? = null,
    )

    /** Full itemized breakdown shown in the chat bottom bar and tap-to-inspect Context Gauge sheet. */
    data class ContextMeterSnapshot(
        val deviceLabel: String,
        val concreteRouteId: String?,
        val concreteBackend: String?,
        val windowTokens: Int,
        val windowKnown: Boolean,
        val sourceLabel: String,
        val isFailover: Boolean,
        val isExactUsage: Boolean,
        val rangeLabel: String?,
        val identityTokens: Int,
        val memoriesTokens: Int,
        val memoriesCount: Int,
        val vaultDocsTokens: Int,
        val pinnedDocsCount: Int,
        val summaryTokens: Int,
        val historyTokens: Int,
        val draftTokens: Int,
        val outputReserveTokens: Int,
        val keptTurns: Int,
        val trimmedTurns: Int,
        val totalUsedTokens: Int,
        val percentUsed: Int,
        val pressureHigh: Boolean,
    )

    /**
     * Resolves which concrete compute device and context window will handle the next turn.
     * Unlike a naive `maxOrNull()` across all routes, `SMART_AUTO` mirrors `SmartRouteSelector`
     * (or the last reply's concrete route), `ONBOARD` reports the device's actual NPU window,
     * `LOCAL_GGUF` reports its live RAM-aware window, and remote servers prefer manual override
     * -> live `/props` / `/slots` / `/v1/models` / `/api/show` detection -> last reply telemetry
     * -> fallback default (flagged `windowKnown = false` so the UI offers 1-tap override).
     */
    fun resolveDeviceWindow(
        preferredRoute: com.chirasu.mimiai.data.RouteEntity?,
        routes: List<com.chirasu.mimiai.data.RouteEntity>,
        statuses: Map<String, RouteMonitor.Status>,
        details: Map<String, HealthResult>,
        autoFailover: Boolean,
        draftPrompt: String,
        effortRequested: Boolean,
        hasPinnedDocs: Boolean,
        hasLocalGgufModel: Boolean,
        localGgufWindowProvider: (com.chirasu.mimiai.data.RouteEntity) -> Int,
        onboardDefaultWindow: Int,
        lastReplyRouteId: String? = null,
        lastReplyWindow: Int? = null,
    ): ResolvedDeviceWindow {
        if (preferredRoute == null) {
            return ResolvedDeviceWindow(
                concreteRoute = null,
                windowTokens = DEFAULT_WINDOW,
                windowKnown = false,
                sourceLabel = "Default fallback",
                deviceLabel = "No route",
            )
        }

        val isOffline = statuses[preferredRoute.id] == RouteMonitor.Status.OFFLINE
        val effective = if (isOffline && autoFailover && preferredRoute.backendType != "SMART_AUTO" && preferredRoute.backendType != "AUTO") {
            val candidates = routes.filter {
                it.isEnabled && it.id != preferredRoute.id &&
                    it.capability != com.chirasu.mimiai.data.RouteCapability.VISION &&
                    statuses[it.id] == RouteMonitor.Status.ONLINE
            }
            candidates.firstOrNull { it.backendType == preferredRoute.backendType }
                ?: candidates.firstOrNull { it.backendType == "LOCAL_GGUF" }
                ?: candidates.firstOrNull()
                ?: preferredRoute
        } else {
            preferredRoute
        }
        val isFailover = effective.id != preferredRoute.id

        // SMART_AUTO: resolve the exact concrete route SmartRouteSelector would choose now.
        if (effective.backendType == "SMART_AUTO") {
            val chosen = SmartRouteSelector.selectBestRoute(
                prompt = draftPrompt,
                effortRequested = effortRequested,
                routes = routes,
                statuses = statuses,
                details = details,
                hasPinnedDocs = hasPinnedDocs,
                hasLocalGgufModel = hasLocalGgufModel,
            )?.route ?: lastReplyRouteId?.let { id -> routes.firstOrNull { it.id == id && it.isEnabled } }
            if (chosen != null) {
                val inner = resolveConcreteWindow(
                    route = chosen,
                    details = details,
                    localGgufWindowProvider = localGgufWindowProvider,
                    onboardDefaultWindow = onboardDefaultWindow,
                    lastReplyRouteId = lastReplyRouteId,
                    lastReplyWindow = lastReplyWindow,
                )
                return inner.copy(
                    deviceLabel = "Auto → ${chosen.displayName}",
                    isFailover = false,
                )
            }
        }

        // AUTO (MoE): bounded by participating online experts; show exact active range when heterogeneous.
        if (effective.backendType == "AUTO") {
            val onlineExperts = routes.filter {
                it.isEnabled && it.backendType != "AUTO" && it.backendType != "SMART_AUTO" &&
                    it.capability != com.chirasu.mimiai.data.RouteCapability.VISION &&
                    statuses[it.id] == RouteMonitor.Status.ONLINE
            }
            val windows = onlineExperts.map { r ->
                resolveConcreteWindow(
                    route = r,
                    details = details,
                    localGgufWindowProvider = localGgufWindowProvider,
                    onboardDefaultWindow = onboardDefaultWindow,
                    lastReplyRouteId = lastReplyRouteId,
                    lastReplyWindow = lastReplyWindow,
                ).windowTokens
            }
            val minWin = windows.minOrNull()
            val maxWin = windows.maxOrNull()
            val win = minWin ?: details[effective.id]?.contextTokens ?: DEFAULT_WINDOW
            val range = if (minWin != null && maxWin != null && minWin != maxWin) {
                "${formatCompact(minWin)}–${formatCompact(maxWin)}"
            } else null
            return ResolvedDeviceWindow(
                concreteRoute = onlineExperts.firstOrNull() ?: effective,
                windowTokens = win.coerceAtLeast(1024),
                windowKnown = minWin != null || details[effective.id]?.contextTokens != null,
                sourceLabel = if (range != null) "MoE experts ($range)" else "MoE router",
                deviceLabel = if (onlineExperts.size == 1) "MoE → ${onlineExperts.first().displayName}" else "MoE (${onlineExperts.size} nodes)",
                isFailover = isFailover,
                rangeLabel = range,
            )
        }

        return resolveConcreteWindow(
            route = effective,
            details = details,
            localGgufWindowProvider = localGgufWindowProvider,
            onboardDefaultWindow = onboardDefaultWindow,
            lastReplyRouteId = lastReplyRouteId,
            lastReplyWindow = lastReplyWindow,
        ).copy(isFailover = isFailover)
    }

    private fun resolveConcreteWindow(
        route: com.chirasu.mimiai.data.RouteEntity,
        details: Map<String, HealthResult>,
        localGgufWindowProvider: (com.chirasu.mimiai.data.RouteEntity) -> Int,
        onboardDefaultWindow: Int,
        lastReplyRouteId: String?,
        lastReplyWindow: Int?,
    ): ResolvedDeviceWindow {
        val explicit = route.contextWindow?.takeIf { it > 0 }
        if (explicit != null) {
            return ResolvedDeviceWindow(
                concreteRoute = route,
                windowTokens = explicit.coerceAtLeast(1024),
                windowKnown = true,
                sourceLabel = "Manual override",
                deviceLabel = route.displayName,
            )
        }
        val detected = details[route.id]?.contextTokens?.takeIf { it > 0 }
        if (detected != null) {
            return ResolvedDeviceWindow(
                concreteRoute = route,
                windowTokens = detected.coerceAtLeast(1024),
                windowKnown = true,
                sourceLabel = when (route.backendType) {
                    "LOCAL_GGUF" -> "On-device RAM budget"
                    "ONBOARD" -> "On-device NPU budget"
                    else -> "Detected from server"
                },
                deviceLabel = route.displayName,
            )
        }
        if (route.backendType == "LOCAL_GGUF") {
            return ResolvedDeviceWindow(
                concreteRoute = route,
                windowTokens = localGgufWindowProvider(route).coerceAtLeast(1024),
                windowKnown = true,
                sourceLabel = "On-device RAM budget",
                deviceLabel = route.displayName,
            )
        }
        if (route.backendType == "ONBOARD") {
            return ResolvedDeviceWindow(
                concreteRoute = route,
                windowTokens = onboardDefaultWindow.coerceAtLeast(1024),
                windowKnown = true,
                sourceLabel = "On-device NPU budget",
                deviceLabel = route.displayName,
            )
        }
        if (lastReplyRouteId == route.id && lastReplyWindow != null && lastReplyWindow > 0 && lastReplyWindow != DEFAULT_WINDOW) {
            return ResolvedDeviceWindow(
                concreteRoute = route,
                windowTokens = lastReplyWindow.coerceAtLeast(1024),
                windowKnown = true,
                sourceLabel = "Last reply telemetry",
                deviceLabel = route.displayName,
            )
        }
        return ResolvedDeviceWindow(
            concreteRoute = route,
            windowTokens = DEFAULT_WINDOW,
            windowKnown = false,
            sourceLabel = "Estimated default (tap to set)",
            deviceLabel = route.displayName,
        )
    }

    /**
     * Computes the live context meter snapshot for the chat screen, anchoring against the server's
     * exact last-turn usage when available for the same route and adding live deltas for newer turns
     * and the current draft.
     */
    fun computeMeterSnapshot(
        resolved: ResolvedDeviceWindow,
        identityTokens: Int,
        memoriesTokens: Int,
        memoriesCount: Int,
        vaultDocsTokens: Int,
        pinnedDocsCount: Int,
        summaryTokens: Int,
        chatTurnTokenCosts: List<Pair<Long, Int>>,
        draftTokens: Int,
        configuredOutput: Int,
        effort: Boolean,
        lastExactAssistantId: Long? = null,
        lastExactRouteId: String? = null,
        lastExactPromptTokens: Int? = null,
        lastExactCompletionTokens: Int? = null,
    ): ContextMeterSnapshot {
        val window = resolved.windowTokens.coerceAtLeast(1024)
        val alloc = allocate(
            windowTokens = window,
            identityTokens = identityTokens,
            configuredOutput = configuredOutput,
            effort = effort,
        )
        val optionalFixed = memoriesTokens + vaultDocsTokens + summaryTokens
        val historyBudget = (alloc.contextTokens - optionalFixed).coerceAtLeast(alloc.historyFloor)

        var keptTurns = 0
        var keptHistoryTokens = 0
        for ((_, cost) in chatTurnTokenCosts.asReversed()) {
            if (keptTurns >= 24) break
            if (keptHistoryTokens + cost > historyBudget) break
            keptHistoryTokens += cost
            keptTurns++
        }
        val totalRawHistoryTokens = chatTurnTokenCosts.takeLast(24).sumOf { it.second }
        val trimmedTurns = (chatTurnTokenCosts.size - keptTurns).coerceAtLeast(0)

        val estimatedPromptUsed = identityTokens + memoriesTokens + vaultDocsTokens + summaryTokens + keptHistoryTokens + draftTokens

        val sameRouteAnchor = lastExactAssistantId != null &&
            lastExactPromptTokens != null && lastExactPromptTokens > 0 &&
            resolved.concreteRoute?.id != null &&
            lastExactRouteId == resolved.concreteRoute.id &&
            trimmedTurns == 0

        val totalUsed = if (sameRouteAnchor) {
            val deltaAfterAnchor = chatTurnTokenCosts
                .filter { it.first > lastExactAssistantId!! }
                .sumOf { it.second }
            val anchored = lastExactPromptTokens!! + (lastExactCompletionTokens ?: 0) + deltaAfterAnchor + draftTokens
            anchored.coerceAtLeast(identityTokens + draftTokens).coerceAtMost(window)
        } else {
            estimatedPromptUsed.coerceAtMost(window)
        }

        val pct = ((totalUsed * 100) / window).coerceIn(0, 100)
        val pressureHigh = (trimmedTurns > 0 && totalRawHistoryTokens > historyBudget) || pct >= 85

        return ContextMeterSnapshot(
            deviceLabel = resolved.deviceLabel,
            concreteRouteId = resolved.concreteRoute?.id,
            concreteBackend = resolved.concreteRoute?.backendType,
            windowTokens = window,
            windowKnown = resolved.windowKnown,
            sourceLabel = resolved.sourceLabel,
            isFailover = resolved.isFailover,
            isExactUsage = sameRouteAnchor,
            rangeLabel = resolved.rangeLabel,
            identityTokens = identityTokens,
            memoriesTokens = memoriesTokens,
            memoriesCount = memoriesCount,
            vaultDocsTokens = vaultDocsTokens,
            pinnedDocsCount = pinnedDocsCount,
            summaryTokens = summaryTokens,
            historyTokens = keptHistoryTokens,
            draftTokens = draftTokens,
            outputReserveTokens = alloc.outputTokens,
            keptTurns = keptTurns,
            trimmedTurns = trimmedTurns,
            totalUsedTokens = totalUsed,
            percentUsed = pct,
            pressureHigh = pressureHigh,
        )
    }
}
