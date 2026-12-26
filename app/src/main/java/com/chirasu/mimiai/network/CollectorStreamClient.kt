package com.chirasu.mimiai.network

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.R
import com.chirasu.mimiai.agent.AutonomousSreEngine
import com.chirasu.mimiai.data.FleetIncidentEntity
import com.chirasu.mimiai.data.FleetRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Pillar 2: Event-Driven Collector 2.0 SSE Stream & Pre-Triaged `ntfy` Push Nerve Mesh.
 *
 * - Maintains High-Availability failover between Primary (`demo-nexus`) and Secondary (`demo-headscale`)
 *   Collector 2.0 daemons over Server-Sent Events (`/events`) with automatic `/snapshot` fallback.
 * - Optional sub-second Tailnet `ntfy` JSON stream listener: when an alert fires, immediately runs
 *   [FleetTroubleshooter.investigate] (and [AutonomousSreEngine.tryAutoHealServiceFailure] if Tier-0
 *   Auto-Heal is enabled) so notifications arrive ALREADY pre-triaged with root cause!
 */
object CollectorStreamClient {

    data class NodeSample(
        val hostname: String,
        val ip: String,
        val online: Boolean,
        val latencyMs: Long,
    )

    data class CollectorLiveFrame(
        val collectorHost: String = "",
        val sourceUrl: String = "",
        val sequence: Long = 0L,
        val updatedAtMs: Long = 0L,
        val onlineCount: Int = 0,
        val totalCount: Int = 0,
        val nodes: Map<String, NodeSample> = emptyMap(),
        val aiEndpointsOnline: Map<String, Boolean> = emptyMap(),
        val cpuTempC: Int? = null,
        val load1: Double? = null,
        val memPct: Int? = null,
        val diskPct: Int? = null,
        val failedUnits: List<String> = emptyList(),
        val peerHealthy: Boolean? = null,
        val lanCount: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sseJob: Job? = null
    private var ntfyJob: Job? = null

    private val _latestFrame = MutableStateFlow<CollectorLiveFrame?>(null)
    val latestFrame: StateFlow<CollectorLiveFrame?> = _latestFrame.asStateFlow()

    private val _streamConnected = MutableStateFlow(false)
    val streamConnected: StateFlow<Boolean> = _streamConnected.asStateFlow()

    /** Normalizes a `/snapshot` or base collector URL into `(/events, /snapshot)` URL pair. */
    fun deriveEndpoints(rawUrl: String): Pair<String, String>? {
        val clean = rawUrl.trim().trimEnd('/')
        if (clean.isBlank()) return null
        val base = clean.removeSuffix("/snapshot").removeSuffix("/events")
        return "$base/events" to "$base/snapshot"
    }

    /** Pure-Kotlin parser for Collector 2.0 JSON snapshot frames (unit-testable). */
    fun parseSnapshotJson(rawJson: String, sourceUrl: String = ""): CollectorLiveFrame? = runCatching {
        val root = JSONObject(rawJson)
        val nodesObj = root.optJSONObject("nodes") ?: return@runCatching null
        val nodesMap = LinkedHashMap<String, NodeSample>()
        val nKeys = nodesObj.keys()
        while (nKeys.hasNext()) {
            val host = nKeys.next()
            val item = nodesObj.optJSONObject(host) ?: continue
            nodesMap[host] = NodeSample(
                hostname = host,
                ip = item.optString("ip"),
                online = item.optBoolean("online", false),
                latencyMs = item.optLong("latencyMs", 0L),
            )
        }
        val aiMap = LinkedHashMap<String, Boolean>()
        root.optJSONObject("aiEndpoints")?.let { aiObj ->
            val aKeys = aiObj.keys()
            while (aKeys.hasNext()) {
                val name = aKeys.next()
                aiMap[name] = aiObj.optJSONObject(name)?.optBoolean("online", false) ?: false
            }
        }
        val lv = root.optJSONObject("localVitals")
        val failed = mutableListOf<String>()
        lv?.optJSONArray("failedUnits")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { failed += it }
            }
        }
        CollectorLiveFrame(
            collectorHost = root.optString("collectorHost"),
            sourceUrl = sourceUrl,
            sequence = root.optLong("sequence", 0L),
            updatedAtMs = root.optLong("updatedAtMs", System.currentTimeMillis()),
            onlineCount = root.optInt("onlineCount", nodesMap.values.count { it.online }),
            totalCount = root.optInt("totalCount", nodesMap.size),
            nodes = nodesMap,
            aiEndpointsOnline = aiMap,
            cpuTempC = lv?.optInt("cpuTempC", -1)?.takeIf { it > 0 },
            load1 = lv?.optDouble("load1")?.takeIf { !it.isNaN() },
            memPct = lv?.optInt("memPct", -1)?.takeIf { it >= 0 },
            diskPct = lv?.optInt("diskPct", -1)?.takeIf { it >= 0 },
            failedUnits = failed,
            peerHealthy = if (root.has("peerHealthy") && !root.isNull("peerHealthy")) root.optBoolean("peerHealthy") else null,
            lanCount = root.optInt("lanCount", 0),
        )
    }.getOrNull()

    /**
     * Fetches one HA snapshot trying [primaryUrl] first, seamlessly failing over to [secondaryUrl].
     */
    suspend fun fetchHaSnapshot(
        primaryUrl: String,
        secondaryUrl: String = "",
    ): CollectorLiveFrame? = withContext(Dispatchers.IO) {
        val candidates = listOfNotNull(
            deriveEndpoints(primaryUrl)?.second,
            deriveEndpoints(secondaryUrl)?.second,
        ).distinct()
        val fastClient = AppGraph.http.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        for (snapUrl in candidates) {
            val frame = runCatching {
                fastClient.newCall(Request.Builder().url(snapUrl).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else parseSnapshotJson(resp.body?.string().orEmpty(), snapUrl)
                }
            }.getOrNull()
            if (frame != null) {
                _latestFrame.value = frame
                return@withContext frame
            }
        }
        null
    }

    /** Starts live SSE consumption while Constellation / Topology UI is active (auto-cancels on stop). */
    fun startForegroundSse() {
        if (sseJob?.isActive == true) return
        sseJob = scope.launch {
            val streamClient = AppGraph.http.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .build()
            while (isActive) {
                val primary = runCatching { AppGraph.preferences.overseerCollectorUrl.first() }.getOrDefault("")
                val secondary = runCatching { AppGraph.preferences.overseerSecondaryCollectorUrl.first() }.getOrDefault("")
                val targets = listOfNotNull(deriveEndpoints(primary), deriveEndpoints(secondary)).distinct()
                if (targets.isEmpty()) {
                    _streamConnected.value = false
                    delay(8_000L)
                    continue
                }
                var connectedAny = false
                for ((eventsUrl, snapUrl) in targets) {
                    if (!isActive) break
                    val streamed = runCatching {
                        val req = Request.Builder()
                            .url(eventsUrl)
                            .header("Accept", "text/event-stream")
                            .get()
                            .build()
                        streamClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) return@use false
                            _streamConnected.value = true
                            connectedAny = true
                            val src = resp.body?.source() ?: return@use false
                            while (isActive && !src.exhausted()) {
                                val line = src.readUtf8Line() ?: break
                                if (line.startsWith("data:")) {
                                    val payload = line.removePrefix("data:").trim()
                                    parseSnapshotJson(payload, eventsUrl)?.let { _latestFrame.value = it }
                                }
                            }
                            true
                        }
                    }.getOrDefault(false)

                    if (!streamed) {
                        // Collector 1.0 compatibility fallback: poll /snapshot if /events isn't exposed yet
                        fetchHaSnapshot(snapUrl)?.let { connectedAny = true }
                    }
                    if (connectedAny) break
                }
                _streamConnected.value = false
                delay(if (connectedAny) 2_000L else 6_000L)
            }
        }
    }

    fun stopForegroundSse() {
        sseJob?.cancel()
        sseJob = null
        _streamConnected.value = false
    }

    /**
     * Sub-second Self-Hosted Tailnet `ntfy` Push Listener with Immediate Background Pre-Triage!
     */
    fun ensureNtfyAlertListener(context: Context) {
        if (ntfyJob?.isActive == true) return
        val appCtx = context.applicationContext
        ntfyJob = scope.launch {
            val client = AppGraph.http.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build()
            while (isActive) {
                val rawTopic = runCatching { AppGraph.preferences.overseerNtfyUrl.first().trim() }.getOrDefault("")
                if (rawTopic.isBlank()) {
                    delay(15_000L)
                    continue
                }
                val jsonStreamUrl = rawTopic.trimEnd('/') + "/json"
                runCatching {
                    client.newCall(Request.Builder().url(jsonStreamUrl).get().build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val src = resp.body?.source() ?: return@use
                        while (isActive && !src.exhausted()) {
                            val line = src.readUtf8Line() ?: break
                            if (line.isBlank()) continue
                            val evt = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            if (evt.optString("event") != "message") continue
                            val msgBody = evt.optString("message")
                            val title = evt.optString("title", "CHIRASU Fleet Alert")
                            handleIncomingPushAlert(appCtx, title, msgBody)
                        }
                    }
                }
                delay(8_000L)
            }
        }
    }

    private suspend fun handleIncomingPushAlert(context: Context, title: String, rawMessage: String) {
        val inner = runCatching { JSONObject(rawMessage) }.getOrNull()
        val kind = inner?.optString("kind").orEmpty()
        val hosts = mutableListOf<String>()
        inner?.optJSONArray("hosts")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { hosts += it }
            }
        }

        var triageSummary = rawMessage.take(200)
        val firstHost = hosts.firstOrNull()
        if (firstHost != null) {
            // Tier-0 Auto-Heal check for AI daemon drops
            if (kind == "AI_SERVICE_DOWN") {
                val hostAndSvc = when (firstHost) {
                    "rx_640" -> "demo-lab" to "llama-server"
                    "rx_640_vision" -> "demo-lab" to "ollama"
                    "rpi5_ollama" -> "demo-pi5" to "ollama"
                    "rog_ally" -> "demo-handheld" to "llama-server"
                    "searxng" -> "demo-search" to "searxng"
                    else -> null
                }
                if (hostAndSvc != null) {
                    val healed = AutonomousSreEngine.tryAutoHealServiceFailure(context, hostAndSvc.first, hostAndSvc.second)
                    if (healed?.status == AutonomousSreEngine.STATUS_VERIFIED) {
                        triageSummary = "⚡ Auto-healed ${hostAndSvc.second} on ${hostAndSvc.first} & verified healthy!"
                    }
                }
            }

            // Pre-Triage via FleetTroubleshooter if node is still reachable on SSH
            val fleetNode = FleetRegistry.byHostname(firstHost)
            if (fleetNode != null && !triageSummary.startsWith("⚡")) {
                val prefs = AppGraph.preferences
                val port = prefs.fleetSshPort.first()
                val user = prefs.fleetAccountFor(fleetNode).first().ifBlank { fleetNode.defaultUser }
                val pass = FleetControlPlane.resolveSudoPassword(fleetNode.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
                val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
                val inv = runCatching {
                    FleetTroubleshooter.investigate(
                        context = context,
                        node = fleetNode,
                        userQuestion = "Pre-triage push alert: $title",
                        serviceHint = "",
                        username = user,
                        password = pass,
                        privateKey = key,
                        port = port,
                    )
                }.getOrNull()
                if (inv != null && inv.isOnline) {
                    triageSummary = "Pre-triaged: ${inv.buildSummary()}"
                }
                runCatching {
                    AppGraph.db.fleetDao().insertIncident(
                        FleetIncidentEntity(
                            hostname = fleetNode.hostname,
                            kind = kind.ifBlank { "PUSH_ALERT" },
                            severity = "CRITICAL",
                            detail = triageSummary,
                        )
                    )
                }
            }
        }

        val targetHost = firstHost ?: "demo-nexus"
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_INVESTIGATE_NODE, targetHost)
        }
        val pi = PendingIntent.getActivity(
            context,
            title.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, MimiAiApp.CHANNEL_FLEET_WATCHDOG)
            .setSmallIcon(R.drawable.ic_stat_mimi)
            .setContentTitle(title)
            .setContentText(triageSummary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(triageSummary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .addAction(R.drawable.ic_stat_mimi, "Open SRE Plan", pi)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java).notify(7500 + (title.hashCode() and 0x7F), notif)
        }
    }
}
