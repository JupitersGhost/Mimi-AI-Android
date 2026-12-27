package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentProfile
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.data.canText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 1-Tap Overseer Roll Call Engine for the shared CHIRASU Overseer Bridge.
 *
 * Sweeps live Constellation reachability + AI route health strictly read-only, selects the 2 most
 * relevant resident operatives who have real status/alerts to report, gathers lightweight read-only
 * vitals on those spotlight hosts, and kicks off a multi-speaker Bridge sitrep (`Mimi -> Op1 -> Op2`).
 *
 * Hardware safety rule:
 * - `demo-headscale` (`meshadmin`, 1 GB Libre La Frite running Headscale) is checked via passive TCP
 *   reachability ONLY — never spawning an SSH shell or writing a single byte during Roll Call.
 */
object OverseerRollCallEngine {

    /** Low-RAM critical control-plane hosts excluded from SSH shell probes during Roll Call. */
    val SSH_EXCLUDED_CONTROL_HOSTS: Set<String> = setOf("demo-headscale")

    fun isSshVitalsAllowed(hostname: String): Boolean =
        hostname.trim().lowercase(Locale.US) !in SSH_EXCLUDED_CONTROL_HOSTS

    data class NodeRollCallCandidate(
        val hostname: String,
        val ip: String,
        val residentId: String,
        val residentName: String,
        val designation: String,
        val online: Boolean,
        val latencyMs: Long,
        val isPqc: Boolean = false,
        val quarantined: Boolean = false,
        val memPct: Int = 0,
        val diskPct: Int = 0,
        val uptime: String = "",
        val loadAvg: String = "",
        val osInfo: String = "",
        val probeError: String? = null,
    ) {
        val hasAlert: Boolean
            get() = quarantined || !online || memPct >= 82 || diskPct >= 85
    }

    data class PreparedRollCall(
        val spotlightProfiles: List<ResidentProfile>,
        val spotlightCharacterIds: List<String>,
        val visibleUserPrompt: String,
        val fleetSitrepJson: String,
    )

    /**
     * Pure, deterministic operative selector for Overseer Bridge Roll Call:
     * 1. Nodes with real anomalies (quarantined, offline, RAM >= 82%, Disk >= 85%) take top priority.
     * 2. Operatives already sitting in the Bridge room (`presentCharacterIds`) get priority so they participate.
     * 3. Tessa (`O1-030` Dual-GPU Qwen 3.6 32B) when her rig is online, followed by core sentinels
     *    (`kagura` PQC bastion, `rika` mesh stability, `mashu` defense, `sayuri` NAS, `ayatoki` lab).
     */
    fun selectSpotlightOperatives(
        candidates: List<NodeRollCallCandidate>,
        tessaGpuOnline: Boolean,
        presentCharacterIds: List<String>,
        maxCount: Int = 2,
    ): List<String> {
        if (maxCount <= 0) return emptyList()
        val presentKeys = presentCharacterIds
            .map { it.lowercase(Locale.US).removePrefix("character_").removePrefix("chirasu_") }
            .filter { it != "mimi" }
            .toSet()

        val sentinelBonus = mapOf(
            "kagura" to 22,
            "rika" to 20,
            "mashu" to 18,
            "ayatoki" to 17,
            "sayuri" to 16,
            "himari" to 15,
            "shizune" to 14,
        )

        val scored = LinkedHashMap<String, Int>()

        candidates.forEach { c ->
            val id = c.residentId.lowercase(Locale.US)
            if (id == "mimi" || id.isBlank()) return@forEach
            var score = 0
            if (c.quarantined) score += 140
            if (!c.online) score += 95
            if (c.diskPct >= 85) score += 90
            if (c.memPct >= 82) score += 80
            if (id in presentKeys) score += 55
            if (c.online) score += 12
            if (c.isPqc) score += 6
            score += (sentinelBonus[id] ?: 0)
            val prev = scored[id]
            if (prev == null || score > prev) scored[id] = score
        }

        // Include Tessa (O1-030, Dual-GPU Qwen3.6-32B workstation) in candidate pool
        val tessaScore = (if ("tessa" in presentKeys) 55 else 0) + (if (tessaGpuOnline) 30 else 10)
        scored["tessa"] = maxOf(scored["tessa"] ?: 0, tessaScore)

        // Ensure explicitly invited Bridge companions (even non-SSH residents like Yui/Aoi/Artifacts) outrank uninvited healthy nodes
        presentKeys.forEach { pk ->
            if (pk !in scored) scored[pk] = 52
        }

        return scored.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
            .take(maxCount)
    }

    /** Builds the pre-resolved `role = "fleet"` JSON consumed by both `FleetStatusCard` and `PromptBuilder`. */
    fun buildRollCallFleetJson(
        candidates: List<NodeRollCallCandidate>,
        aiRoutesSummary: String,
        handoffNames: List<String>,
    ): String {
        val total = candidates.size
        val online = candidates.count { it.online }
        val offline = total - online
        val pqcCount = candidates.count { it.isPqc }
        val latencies = candidates.filter { it.online && it.latencyMs > 0 }.map { it.latencyMs }
        val avgLat = if (latencies.isNotEmpty()) latencies.sum() / latencies.size else 0L

        val alertsArr = JSONArray()
        val nodesArr = JSONArray()

        candidates.forEach { c ->
            val issue = when {
                c.quarantined -> "QUARANTINED"
                !c.online -> "Offline / Unreachable"
                c.diskPct >= 85 -> "Disk high (${c.diskPct}%)"
                c.memPct >= 82 -> "Memory high (${c.memPct}%)"
                else -> ""
            }
            if (issue.isNotEmpty()) {
                alertsArr.put(
                    JSONObject()
                        .put("node", c.hostname)
                        .put("persona", c.residentName)
                        .put("issue", issue)
                )
            }
            nodesArr.put(
                JSONObject()
                    .put("node", c.hostname)
                    .put("ip", c.ip)
                    .put("persona", c.residentName)
                    .put("online", c.online)
                    .put("latencyMs", c.latencyMs)
                    .put("pqc", c.isPqc)
                    .put("diskPct", c.diskPct)
                    .put("memPct", c.memPct)
                    .put("uptime", c.uptime)
                    .put("loadAvg", c.loadAvg)
                    .put("osInfo", c.osInfo)
                    .put("error", c.probeError.orEmpty())
            )
        }

        return JSONObject()
            .put("sitrep", true)
            .put("bridgeRollCall", true)
            .put("pending", false)
            .put("totalNodes", total)
            .put("onlineCount", online)
            .put("offlineCount", offline)
            .put("pqcCount", pqcCount)
            .put("avgLatencyMs", avgLat)
            .put("aiRoutesSummary", aiRoutesSummary)
            .put("handoffChain", handoffNames.joinToString(" -> "))
            .put("alerts", alertsArr)
            .put("nodes", nodesArr)
            .toString()
    }

    suspend fun prepareLiveRollCall(
        context: Context,
        presentCharacterIds: List<String>,
    ): PreparedRollCall = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val sshPort = prefs.fleetSshPort.first()
        val linuxNodes = FleetRegistry.nodesFlow.value
        val hardwareRows = runCatching { AppGraph.db.fleetDao().observeHardware().first() }.getOrDefault(emptyList())
        val quarantinedSet = hardwareRows.filter { it.quarantined }.map { it.hostname }.toSet()

        // 1. Parallel read-only TCP reachability + quick route check
        val (pings, _) = coroutineScope {
            val pingJob = async { FleetPinger.pingConstellation(linuxNodes, sshPort = sshPort, timeoutMs = 1500) }
            val routeJob = async {
                withTimeoutOrNull(2200L) { runCatching { AppGraph.routeMonitor.checkAll() } }
            }
            pingJob.await() to routeJob.await()
        }

        val routeStatuses = AppGraph.routeMonitor.statuses.value
        val allRoutes = AppGraph.db.routeDao().getAll().filter { it.isEnabled && it.canText && it.backendType != "SMART_AUTO" && it.backendType != "AUTO" }
        val tessaGpuOnline = routeStatuses[BuiltIns.ROUTE_W5500_RX470] == RouteMonitor.Status.ONLINE
        val aiRoutesSummary = allRoutes.joinToString(" • ") { r ->
            val st = when (routeStatuses[r.id]) {
                RouteMonitor.Status.ONLINE -> "ONLINE"
                RouteMonitor.Status.OFFLINE -> "OFFLINE"
                else -> "IDLE"
            }
            "${r.displayName}: $st"
        }

        val cryptoMap = FleetSsh.lastCryptoByHost.value
        val collectorNodes = CollectorStreamClient.latestFrame.value?.nodes.orEmpty()

        val initialCandidates = linuxNodes.map { node ->
            val primary = ResidentRegistry.primaryForNode(node)
            val ping = pings[node.hostname]
            val col = collectorNodes[node.hostname]
            val isUp = col?.online ?: (ping?.isReachable == true)
            val lat = col?.latencyMs ?: (ping?.latencyMs ?: 0L)
            NodeRollCallCandidate(
                hostname = node.hostname,
                ip = node.ip,
                residentId = primary.id,
                residentName = primary.name,
                designation = primary.designation,
                online = isUp,
                latencyMs = lat,
                isPqc = cryptoMap[node.hostname]?.isHybridPqc == true,
                quarantined = node.hostname in quarantinedSet,
            )
        }

        val spotlightKeys = selectSpotlightOperatives(
            candidates = initialCandidates,
            tessaGpuOnline = tessaGpuOnline,
            presentCharacterIds = presentCharacterIds,
            maxCount = 2,
        )

        // 2. Lightweight read-only SSH vitals ONLY on spotlighted online Linux hosts (NEVER demo-headscale!)
        val keyedNodes = prefs.fleetKeyedNodes.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }

        val vitalsByHost = coroutineScope {
            spotlightKeys.mapNotNull { key ->
                val prof = ResidentRegistry.byNameOrAlias(key) ?: return@mapNotNull null
                val node = linuxNodes.firstOrNull { it.hostname.equals(prof.hostname, ignoreCase = true) } ?: return@mapNotNull null
                val cand = initialCandidates.firstOrNull { it.hostname == node.hostname }
                if (cand?.online != true || !isSshVitalsAllowed(node.hostname)) return@mapNotNull null
                async {
                    val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                    val telemetry = withTimeoutOrNull(3600L) {
                        runCatching {
                            FleetSshClient.probe(
                                node = node,
                                username = user,
                                password = if (node.hostname in keyedNodes) null else fallbackPass,
                                port = sshPort,
                                context = context,
                                sshTimeoutMs = 3200,
                            )
                        }.getOrNull()
                    }
                    node.hostname to telemetry
                }
            }.awaitAll().toMap()
        }

        val enrichedCandidates = initialCandidates.map { c ->
            val t = vitalsByHost[c.hostname]
            if (t == null || t.error != null) {
                c.copy(probeError = t?.error)
            } else {
                c.copy(
                    memPct = t.memPct,
                    diskPct = t.diskPct,
                    uptime = t.uptime,
                    loadAvg = t.loadAvg,
                    osInfo = t.osInfo,
                )
            }
        }

        // 3. Resolve CharacterEntity IDs & short handoff handles for spotlighted operatives
        val spotlightCharIds = mutableListOf<String>()
        val spotlightProfiles = mutableListOf<ResidentProfile>()
        val handoffHandles = mutableListOf<String>()

        for (key in spotlightKeys) {
            val prof = ResidentRegistry.byNameOrAlias(key)
            if (prof != null) spotlightProfiles += prof
            val charId = ChirasuCardDeck.resolveOrSeedResidentCharacterId(
                context = context,
                db = AppGraph.db,
                hostname = prof?.hostname.orEmpty(),
                residentToken = key,
            )
            if (charId != BuiltIns.CHARACTER_MIMI && charId !in spotlightCharIds) {
                spotlightCharIds += charId
                val entity = AppGraph.db.characterDao().getById(charId)
                val short = if (entity != null) OverseerBridgeEngine.shortName(entity) else (prof?.name ?: key)
                handoffHandles += short
            }
        }

        val fleetJson = buildRollCallFleetJson(
            candidates = enrichedCandidates,
            aiRoutesSummary = aiRoutesSummary,
            handoffNames = handoffHandles,
        )

        val mentionTrail = handoffHandles.joinToString(" and ") { "@$it" }
        val visiblePrompt = if (handoffHandles.isNotEmpty()) {
            "📡 Overseer Roll Call — Mimi, give our live Constellation & AI route sitrep, then check in with $mentionTrail for their station reports."
        } else {
            "📡 Overseer Roll Call — Mimi, give our live Constellation & AI route sitrep."
        }

        PreparedRollCall(
            spotlightProfiles = spotlightProfiles,
            spotlightCharacterIds = spotlightCharIds,
            visibleUserPrompt = visiblePrompt,
            fleetSitrepJson = fleetJson,
        )
    }
}
