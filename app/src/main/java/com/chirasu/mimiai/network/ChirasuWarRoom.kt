package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentProfile
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.data.canText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Pillar 7: Multi-Operative CHIRASU War Room.
 *
 * Dispatches 3–5 specialized CHIRASU operatives concurrently across their real hosts, gathers
 * verified live SSH/HTTP telemetry from each node, generates authentic in-character field briefs,
 * and synthesizes a unified cross-host War Room Tactical Assessment.
 */
object ChirasuWarRoom {

    data class OperativeFieldReport(
        val profile: ResidentProfile,
        val hostname: String,
        val ip: String,
        val hostOnline: Boolean,
        val rawTelemetry: String,
        val spokenBrief: String,
    )

    data class WarRoomResult(
        val topic: String,
        val reports: List<OperativeFieldReport>,
        val commanderSynthesis: String,
        val routeUsed: String,
    ) {
        fun toMarkdown(): String = buildString {
            appendLine("### ⚡ CHIRASU Multi-Operative War Room")
            appendLine("_Objective:_ **$topic** • _Inference:_ `$routeUsed`")
            appendLine()
            reports.forEach { r ->
                val dot = if (r.hostOnline) "🟢" else "🔴"
                appendLine("#### $dot ${r.profile.fullName} (`${r.profile.designation}` · `${r.hostname}`)")
                appendLine(r.spokenBrief)
                appendLine()
            }
            appendLine("---")
            appendLine("#### 🛰️ Command Synthesis (Mimi `O1-000` × Tessa `O1-030`)")
            appendLine(commanderSynthesis)
        }.trim()
    }

    /**
     * Pure-Kotlin specialist selector: picks 3–4 domain-matched CHIRASU operatives based on [topic]
     * (honoring any explicitly named operatives first!).
     */
    fun selectOperativesForTopic(topic: String, maxCount: Int = 4): List<ResidentProfile> {
        val lower = topic.lowercase(Locale.US)
        val explicit = ResidentRegistry.ALL_RESIDENTS.filter { r ->
            r.id != "mimi" && r.aliases.any { a ->
                a.length >= 3 && Regex("\\b${Regex.escape(a)}(?:-tan)?\\b").containsMatchIn(lower)
            }
        }
        if (explicit.size >= 2) return explicit.take(maxCount)

        val domainIds = when {
            Regex("security|firewall|ssh|pqc|quarantine|intrusion|audit|attack|stealth").containsMatchIn(lower) ->
                listOf("kagura", "mirai", "yomi", "rena")
            Regex("ai|llm|gpu|vram|model|qwen|ollama|llama|lab|rf|experiment").containsMatchIn(lower) ->
                listOf("tessa", "ayatoki", "astrae", "hibiki")
            Regex("build|docker|podman|container|ci|deploy").containsMatchIn(lower) ->
                listOf("mitsu", "ayatoki", "himari", "kagura")
            else ->
                listOf("frita", "himari", "kagura", "ayatoki")
        }
        val selected = (explicit + domainIds.mapNotNull { id -> ResidentRegistry.ALL_RESIDENTS.firstOrNull { it.id == id } })
            .distinctBy { it.id }
            .take(maxCount)
        return selected
    }

    suspend fun conveneWarRoom(
        context: Context,
        topic: String,
    ): WarRoomResult = withContext(Dispatchers.IO) {
        val cleanTopic = topic.trim().ifBlank { "Full Constellation Security & Compute Readiness" }
        val team = selectOperativesForTopic(cleanTopic, maxCount = 4)

        val allRoutes = AppGraph.db.routeDao().getAll()
        val statuses = AppGraph.routeMonitor.statuses.value
        val hasGguf = AppGraph.localGguf.resolveModelFile(null) != null
        val chosenRoute = SmartRouteSelector.selectBestRoute(
            prompt = "architect $cleanTopic",
            effortRequested = false,
            routes = allRoutes.filter { it.canText },
            statuses = statuses,
            hasLocalGgufModel = hasGguf,
        )?.route ?: allRoutes.first { it.canText }
        val adapter = AppGraph.inferenceRouter.adapter(chosenRoute)

        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val sem = Semaphore(4)
        // Step 1: Gather live host telemetry from each operative's real node in parallel
        val rawFindings = coroutineScope {
            team.map { op ->
                async {
                    sem.withPermit {
                        if (op.id == "tessa") {
                            val ws = UniversalNodeController.inspectWorkstationWithFallback(context, "demo-gpu-02")
                            val trace = "Host: demo-gpu-02 (${ws.ip}) • Online=${ws.online} • Tier=${ws.tier.badge} • GPU=${ws.gpuSummary} • Model=${ws.activeModel} • ${ws.detail}"
                            Triple(op, ws.online to "100.64.99.26", trace)
                        } else {
                            val node = FleetRegistry.byHostname(op.hostname)
                            if (node == null) {
                                Triple(op, false to "", "Node ${op.hostname} not in active roster")
                            } else {
                                val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                                val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPass)
                                val vitals = FleetOverseer2.fetchNodeVitalsAndServices(context, node, user, pass, key, port)
                                val trace = if (!vitals.isOnline) {
                                    "${node.hostname} (${node.ip}) OFFLINE: ${vitals.error ?: "unreachable"}"
                                } else {
                                    buildString {
                                        append("${node.hostname} (${node.ip}) ONLINE")
                                        vitals.cpuTempC?.let { append(" • CPU ${it}°C") }
                                        if (vitals.gpus.isNotEmpty()) append(" • GPU: ${vitals.gpus.joinToString { it.summary }}")
                                        if (vitals.services.isNotEmpty()) append(" • Daemons: ${vitals.services.joinToString { "${it.name}=${it.state}" }}")
                                    }
                                }
                                Triple(op, vitals.isOnline to node.ip, trace)
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        // Step 2: Generate each operative's brief in-character grounded in her live host readout
        val reports = coroutineScope {
            rawFindings.map { (op, statePair, trace) ->
                async {
                    val (online, ip) = statePair
                    val sys = """
                        You are ${op.fullName} (${op.designation}) of CHIRASU on host `${op.hostname}`.
                        Role: ${op.role}. Personality: ${op.voiceBrief}
                        Give a crisp 2-3 sentence War Room field brief addressing "$cleanTopic" strictly from your LIVE TELEMETRY below. Never invent metrics, no stage directions.
                        LIVE TELEMETRY: $trace
                    """.trimIndent()
                    val req = GenerationRequest(
                        route = chosenRoute,
                        model = chosenRoute.model,
                        systemPrompt = sys,
                        messages = listOf(AiMessage("user", "Report status for War Room objective: $cleanTopic")),
                        temperature = 0.65,
                        topP = 0.9,
                        maxTokens = 220,
                        effort = false,
                        contextWindow = chosenRoute.contextWindow ?: 4096,
                    )
                    val brief = withTimeoutOrNull(18_000L) {
                        runCatching { adapter.complete(req).text.trim() }.getOrNull()
                    }?.takeIf { it.isNotBlank() } ?: trace
                    OperativeFieldReport(op, if (op.id == "tessa") "demo-gpu-02" else op.hostname, ip, online, trace, brief)
                }
            }.awaitAll()
        }

        // Step 3: Command Synthesis across all operatives
        val synthPrompt = buildString {
            appendLine("War Room Objective: \"$cleanTopic\"")
            appendLine("Cross-Node Operative Reports:")
            reports.forEach { r ->
                appendLine("- ${r.profile.name} (${r.hostname}, online=${r.hostOnline}): ${r.spokenBrief} [raw: ${r.rawTelemetry}]")
            }
            appendLine()
            appendLine("Synthesize a sharp 3-5 sentence CHIRASU Overseer tactical assessment in Mimi's voice: highlight cross-node correlations, flag any offline/unhealthy systems, and state the exact recommended next action.")
        }
        val synthReq = GenerationRequest(
            route = chosenRoute,
            model = chosenRoute.model,
            systemPrompt = BuiltIns.MIMI_CORE,
            messages = listOf(AiMessage("user", synthPrompt)),
            temperature = 0.55,
            topP = 0.9,
            maxTokens = 380,
            effort = false,
            contextWindow = chosenRoute.contextWindow ?: 4096,
        )
        val synthesis = withTimeoutOrNull(22_000L) {
            runCatching { adapter.complete(synthReq).text.trim() }.getOrNull()
        }?.takeIf { it.isNotBlank() }
            ?: "${reports.count { it.hostOnline }}/${reports.size} War Room hosts online. Review individual operative telemetry above."

        WarRoomResult(
            topic = cleanTopic,
            reports = reports,
            commanderSynthesis = synthesis,
            routeUsed = chosenRoute.displayName,
        )
    }
}
