package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.data.canText
import org.json.JSONObject

/**
 * Gemini-style task-aware compute router for `Smart Auto (Best Node)`.
 *
 * Inspects prompt complexity (code, architecture, length, reasoning/effort, fleet diagnostics)
 * against currently ONLINE text routes and picks the single best available node, gracefully
 * falling back to on-device Local GGUF or Onboard NPU when off-grid.
 *
 * Pure Kotlin (no Android framework dependencies in [selectBestRoute]) so every routing
 * branch can be verified directly in JVM unit tests.
 */
object SmartRouteSelector {

    enum class Tier(val label: String) {
        HEAVY("Deep Compute"),
        FAST("Low-Latency"),
        OFFGRID("On-Device Offline"),
    }

    data class Decision(
        val route: RouteEntity,
        val tier: Tier,
        val reason: String,
    )

    private val HEAVY_KEYWORDS = listOf(
        "```", "refactor", "architect", "architecture", "algorithm", "optimize",
        "debug", "stacktrace", "exception", "kotlin", "python", "rust", "typescript",
        "dockerfile", "kubernetes", "terraform", "sql", "systemd", "nginx", "caddy",
        "headscale", "wireguard", "post-quantum", "ml-kem", "ml-dsa", "cipher",
        "compare ", "analyze ", "explain in detail", "step by step", "write a script",
        "write a function", "security audit", "code review", "sitrep",
    )

    private val GREETING_OR_SHORT = Regex(
        "^(hi|hey|hello|yo|sup|thanks|thank you|ok|okay|cool|nice|good morning|good night|gm|gn|ping)[!.?\\s]*$",
        RegexOption.IGNORE_CASE,
    )

    fun classifyTier(
        prompt: String,
        effortRequested: Boolean,
        hasPinnedDocs: Boolean = false,
    ): Pair<Tier, String> {
        val trimmed = prompt.trim()
        val lower = trimmed.lowercase()

        if (effortRequested) {
            return Tier.HEAVY to "Thinking/effort mode requested -> selecting flagship compute node"
        }
        if (hasPinnedDocs) {
            return Tier.HEAVY to "Pinned Knowledge Vault context attached -> selecting high-context node"
        }
        val matchedKeyword = HEAVY_KEYWORDS.firstOrNull { lower.contains(it) }
        if (matchedKeyword != null) {
            return Tier.HEAVY to "Technical/complex task detected ('$matchedKeyword') -> routing to high-capacity node"
        }
        if (trimmed.length >= 300 || trimmed.lines().size >= 5) {
            return Tier.HEAVY to "Long multi-part prompt (${trimmed.length} chars) -> routing to high-capacity node"
        }
        if (GREETING_OR_SHORT.matches(trimmed) || trimmed.length <= 90) {
            return Tier.FAST to "Short conversational prompt -> picking fastest online node"
        }
        return Tier.FAST to "Standard prompt -> balancing responsiveness across online nodes"
    }

    /**
     * Selects the optimal single concrete text route from [routes] given live [statuses] and [details].
     * Never returns another meta route (`AUTO` or `SMART_AUTO`).
     */
    fun selectBestRoute(
        prompt: String,
        effortRequested: Boolean,
        routes: List<RouteEntity>,
        statuses: Map<String, RouteMonitor.Status>,
        details: Map<String, HealthResult> = emptyMap(),
        hasPinnedDocs: Boolean = false,
        hasLocalGgufModel: Boolean = false,
        excludeRouteIds: Set<String> = emptySet(),
        deviceThermalElevated: Boolean = false,
    ): Decision? {
        val concrete = routes.filter {
            it.isEnabled &&
                it.canText &&
                it.backendType != "AUTO" &&
                it.backendType != "SMART_AUTO" &&
                it.id !in excludeRouteIds
        }
        if (concrete.isEmpty()) return null

        val online = concrete.filter { statuses[it.id] == RouteMonitor.Status.ONLINE }
        val remoteOnline = online.filter { it.backendType != "LOCAL_GGUF" && it.backendType != "ONBOARD" }
        val localOnline = online.filter { it.backendType == "LOCAL_GGUF" || it.backendType == "ONBOARD" }

        val (desiredTier, baseReason) = classifyTier(prompt, effortRequested, hasPinnedDocs)

        // Off-grid: no remote Tailnet routes are online -> prefer Local GGUF then Onboard NPU
        if (remoteOnline.isEmpty()) {
            val bestOffline = localOnline.firstOrNull { it.id == BuiltIns.ROUTE_LOCAL_GGUF }
                ?: localOnline.firstOrNull { it.id == BuiltIns.ROUTE_ONBOARD }
                ?: concrete.firstOrNull { it.id == BuiltIns.ROUTE_LOCAL_GGUF && hasLocalGgufModel }
                ?: concrete.firstOrNull { it.id == BuiltIns.ROUTE_ONBOARD }
                ?: concrete.firstOrNull()
            return bestOffline?.let {
                Decision(
                    route = it,
                    tier = Tier.OFFGRID,
                    reason = "Tailnet nodes offline -> automatic off-grid routing to ${it.displayName}",
                )
            }
        }

        val thermalTag = if (deviceThermalElevated) " • Device warm → offloaded to Tailnet" else ""
        if (desiredTier == Tier.HEAVY) {
            // Heavy preference order: W5500+RX470 (32B) -> GTX 1080 Ti (14B) -> RX 640 -> ROG Ally -> largest context remote -> RPi
            val heavyOrder = listOf(
                BuiltIns.ROUTE_W5500_RX470,
                BuiltIns.ROUTE_GTX,
                BuiltIns.ROUTE_RX640,
                BuiltIns.ROUTE_ROG,
                BuiltIns.ROUTE_RPI,
            )
            val chosen = heavyOrder.firstNotNullOfOrNull { id -> remoteOnline.firstOrNull { it.id == id } }
                ?: remoteOnline.maxByOrNull { it.contextWindow ?: details[it.id]?.contextTokens ?: 0 }
                ?: remoteOnline.first()
            return Decision(
                route = chosen,
                tier = Tier.HEAVY,
                reason = "$baseReason (${chosen.displayName}$thermalTag)",
            )
        }

        // Fast/casual tier: prefer responsive online GPU/APU nodes sorted by lowest measured latency,
        // preferring ROG / RX640 / GTX / W5500+RX470 over RPi when latencies are unknown or comparable.
        val fastRank = mapOf(
            BuiltIns.ROUTE_ROG to 0,
            BuiltIns.ROUTE_RX640 to 1,
            BuiltIns.ROUTE_GTX to 2,
            BuiltIns.ROUTE_W5500_RX470 to 3,
            BuiltIns.ROUTE_RPI to 4,
        )
        val chosenFast = remoteOnline.minWithOrNull(
            compareBy<RouteEntity>(
                {
                    val lat = details[it.id]?.latencyMs
                    if (lat != null && lat > 0L && lat < 400L) 0 else 1
                },
                {
                    val lat = details[it.id]?.latencyMs
                    if (lat != null && lat > 0L) lat else Long.MAX_VALUE / 2
                },
                { fastRank[it.id] ?: 10 },
            )
        ) ?: remoteOnline.first()

        val latSuffix = details[chosenFast.id]?.latencyMs?.takeIf { it > 0L }?.let { " • ${it}ms" }.orEmpty()
        return Decision(
            route = chosenFast,
            tier = Tier.FAST,
            reason = "$baseReason (${chosenFast.displayName}$latSuffix$thermalTag)",
        )
    }

    /**
     * Classifies the transport security badge for telemetry inspection.
     */
    fun classifyTransport(route: RouteEntity, pqcHybridActive: Boolean): String = when {
        route.backendType == "LOCAL_GGUF" || route.backendType == "ONBOARD" -> "On-Device Local"
        TailnetGuard.isTailnetHost(route.host) && pqcHybridActive -> "WireGuard + PQC Hybrid"
        TailnetGuard.isTailnetHost(route.host) -> "Tailnet WireGuard"
        route.host.startsWith("https://", ignoreCase = true) || route.port == 443 -> "TLS HTTPS"
        else -> "Direct LAN / HTTP"
    }

    /**
     * Builds the compact JSON stored on `MessageEntity.telemetryJson` (inspected ONLY via long-press).
     */
    fun buildTelemetryJson(
        routeName: String,
        routeId: String,
        model: String,
        ttftMs: Long,
        durationMs: Long,
        promptTokens: Int,
        completionTokens: Int,
        contextWindow: Int,
        transport: String,
        autoTier: String? = null,
        autoReason: String? = null,
        failedOver: Boolean = false,
        pinnedDocsCount: Int = 0,
        usageExact: Boolean = false,
    ): String {
        val genSec = ((durationMs - ttftMs).coerceAtLeast(100L)) / 1000.0
        val tokPerSec = if (completionTokens > 0) (completionTokens / genSec) else 0.0
        return JSONObject().apply {
            put("routeName", routeName)
            put("routeId", routeId)
            put("model", model)
            put("ttftMs", ttftMs.coerceAtLeast(0L))
            put("durationMs", durationMs.coerceAtLeast(0L))
            put("promptTokens", promptTokens.coerceAtLeast(0))
            put("completionTokens", completionTokens.coerceAtLeast(0))
            put("tokPerSec", Math.round(tokPerSec * 10.0) / 10.0)
            put("contextWindow", contextWindow.coerceAtLeast(0))
            put("transport", transport)
            if (usageExact) put("usageExact", true)
            if (!autoTier.isNullOrBlank()) put("autoTier", autoTier)
            if (!autoReason.isNullOrBlank()) put("autoReason", autoReason)
            if (failedOver) put("failedOver", true)
            if (pinnedDocsCount > 0) put("pinnedDocsCount", pinnedDocsCount)
        }.toString()
    }
}
