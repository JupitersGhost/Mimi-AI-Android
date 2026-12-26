package com.chirasu.mimiai.worker

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.R
import com.chirasu.mimiai.data.FleetIncidentEntity
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.FleetSnapshotEntity
import com.chirasu.mimiai.network.FleetPinger
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.widget.MimiFleetWidgetProvider
import kotlinx.coroutines.flow.first
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Proactive Constellation Fleet Watchdog.
 *
 * Runs periodically in the background via WorkManager. When the device has Tailnet reachability,
 * it sweeps the Constellation roster, compares against the persisted baseline, and fires Android
 * notifications whenever a node transitions Offline <-> Online — complete with a one-tap
 * "Investigate with Mimi" deep-link.
 */
class FleetWatchdogWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    data class WatchdogDiff(
        val wentOffline: List<String>,
        val cameOnline: List<String>,
        val isBaseline: Boolean,
    )

    data class DebouncedWatchdogDiff(
        val confirmedStates: Map<String, Boolean>,
        val nextPendingFlaps: Map<String, Boolean>,
        val wentOffline: List<String>,
        val cameOnline: List<String>,
        val isBaseline: Boolean,
    )

    companion object {
        const val UNIQUE_WORK_NAME = "mimi_fleet_watchdog_periodic"
        private const val NOTIF_BASE_ID = 7400

        /**
         * Pure-Kotlin state diffing helper (unit-testable without Android Context).
         * On the first run ([previous] empty), establishes a silent baseline without spamming alerts.
         */
        fun diffNodeStates(
            previous: Map<String, Boolean>,
            current: Map<String, Boolean>,
        ): WatchdogDiff {
            if (previous.isEmpty()) {
                return WatchdogDiff(emptyList(), emptyList(), isBaseline = true)
            }
            val wentOffline = mutableListOf<String>()
            val cameOnline = mutableListOf<String>()
            current.forEach { (host, isOnline) ->
                val wasOnline = previous[host]
                if (wasOnline != null && wasOnline != isOnline) {
                    if (isOnline) cameOnline.add(host) else wentOffline.add(host)
                }
            }
            return WatchdogDiff(
                wentOffline = wentOffline.sorted(),
                cameOnline = cameOnline.sorted(),
                isBaseline = false,
            )
        }

        /**
         * 2-strike flap-debounced transition detector (pure Kotlin, unit-testable):
         * - Offline transitions require 2 consecutive sweeps before alerting (prevents Wi-Fi ↔ 5G
         *   radio hiccup alert storms).
         * - Recovery transitions (offline -> online) confirm immediately so you know a node is back.
         */
        fun diffNodeStatesDebounced(
            confirmedPrevious: Map<String, Boolean>,
            pendingFlaps: Map<String, Boolean>,
            current: Map<String, Boolean>,
        ): DebouncedWatchdogDiff {
            if (confirmedPrevious.isEmpty()) {
                return DebouncedWatchdogDiff(
                    confirmedStates = current,
                    nextPendingFlaps = emptyMap(),
                    wentOffline = emptyList(),
                    cameOnline = emptyList(),
                    isBaseline = true,
                )
            }
            val nextConfirmed = confirmedPrevious.toMutableMap()
            val nextPending = mutableMapOf<String, Boolean>()
            val wentOffline = mutableListOf<String>()
            val cameOnline = mutableListOf<String>()

            current.forEach { (host, isOnline) ->
                val wasConfirmed = confirmedPrevious[host]
                if (wasConfirmed == null) {
                    nextConfirmed[host] = isOnline
                } else if (wasConfirmed == isOnline) {
                    // Stable (or recovered after 1 transient hiccup) -> clear any pending strike
                } else if (isOnline) {
                    // Node came back ONLINE -> confirm recovery immediately
                    nextConfirmed[host] = true
                    cameOnline.add(host)
                } else {
                    // Node observed OFFLINE when previously confirmed ONLINE -> require 2 consecutive strikes
                    if (pendingFlaps[host] == false) {
                        nextConfirmed[host] = false
                        wentOffline.add(host)
                    } else {
                        nextPending[host] = false
                    }
                }
            }
            return DebouncedWatchdogDiff(
                confirmedStates = nextConfirmed,
                nextPendingFlaps = nextPending,
                wentOffline = wentOffline.sorted(),
                cameOnline = cameOnline.sorted(),
                isBaseline = false,
            )
        }

        fun syncSchedule(context: Context, enabled: Boolean, intervalMinutes: Int) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val safeMinutes = intervalMinutes.coerceIn(15, 180).toLong()
            val req = PeriodicWorkRequestBuilder<FleetWatchdogWorker>(safeMinutes, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }

        fun triggerImmediateCheck(context: Context) {
            val req = OneTimeWorkRequestBuilder<FleetWatchdogWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueue(req)
        }

        fun runNow(context: Context) = triggerImmediateCheck(context)

        internal fun parseStateMap(raw: String): Map<String, Boolean> {
            if (raw.isBlank()) return emptyMap()
            return runCatching {
                val obj = JSONObject(raw)
                buildMap {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        put(k, obj.optBoolean(k, false))
                    }
                }
            }.getOrDefault(emptyMap())
        }

        internal fun encodeStateMap(map: Map<String, Boolean>): String =
            JSONObject().apply {
                map.forEach { (k, v) -> put(k, v) }
            }.toString()
    }

    override suspend fun doWork(): Result {
        val prefs = AppGraph.preferences
        if (!prefs.fleetWatchdogEnabled.first()) return Result.success()

        // Avoid false "all 27 nodes offline" storms when Tailscale VPN is turned off
        val port = prefs.fleetSshPort.first()
        val nodes = FleetRegistry.ALL_NODES
        if (nodes.isEmpty()) return Result.success()

        // Prefer optional central Overseer Collector 2.0 (HA Primary -> Secondary failover -> direct ping fallback)
        val collectorUrl = prefs.overseerCollectorUrl.first().trim()
        val secondaryCollectorUrl = prefs.overseerSecondaryCollectorUrl.first().trim()
        val haFrame = if (collectorUrl.isNotBlank() || secondaryCollectorUrl.isNotBlank()) {
            com.chirasu.mimiai.network.CollectorStreamClient.fetchHaSnapshot(collectorUrl, secondaryCollectorUrl)
        } else null
        val collectorSamples = haFrame?.nodes?.mapValues { it.value.online to it.value.latencyMs }
            ?: if (collectorUrl.isNotBlank()) fetchCollectorSnapshot(collectorUrl) else null

        val latencyByHost: Map<String, Long>
        val currentMap: Map<String, Boolean>
        if (!collectorSamples.isNullOrEmpty()) {
            currentMap = collectorSamples.mapValues { it.value.first }
            latencyByHost = collectorSamples.mapValues { it.value.second }
        } else {
            val pingResults = FleetPinger.pingConstellation(nodes = nodes, timeoutMs = 2000, sshPort = port)
            currentMap = pingResults.mapValues { it.value.isReachable }
            latencyByHost = pingResults.mapValues { it.value.latencyMs }
        }
        val onlineCount = currentMap.values.count { it }

        // If 0 nodes answered AND Tailscale VPN isn't detected, the phone itself left the Tailnet —
        // do not fire false offline alerts or overwrite the last known Tailnet baseline!
        if (onlineCount == 0 && !TailnetGuard.isVpnActive(applicationContext)) {
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val previousMap = parseStateMap(prefs.fleetWatchdogLastStates.first())
        val pendingMap = parseStateMap(prefs.fleetWatchdogPendingFlaps.first())
        val diff = diffNodeStatesDebounced(previousMap, pendingMap, currentMap)

        prefs.setFleetWatchdogLastStates(encodeStateMap(diff.confirmedStates))
        prefs.setFleetWatchdogPendingFlaps(encodeStateMap(diff.nextPendingFlaps))

        // Persist telemetry snapshots & incident transitions to Room v11
        runCatching {
            val fleetDao = AppGraph.db.fleetDao()
            val snapshots = currentMap.map { (host, up) ->
                FleetSnapshotEntity(
                    hostname = host,
                    isOnline = up,
                    latencyMs = latencyByHost[host] ?: 0L,
                    timestamp = now,
                )
            }
            fleetDao.insertSnapshots(snapshots)
            fleetDao.pruneSnapshotsBefore(now - 7L * 24L * 60L * 60L * 1000L)

            diff.wentOffline.forEach { host ->
                if (fleetDao.findOpenIncident(host, "NODE_OFFLINE") == null) {
                    fleetDao.insertIncident(
                        FleetIncidentEntity(
                            hostname = host,
                            kind = "NODE_OFFLINE",
                            severity = if (FleetRegistry.byHostname(host)?.isExitNode == true) "CRITICAL" else "WARN",
                            detail = "Confirmed unreachable across 2 consecutive Watchdog sweeps",
                            openedAt = now,
                        )
                    )
                }
            }
            diff.cameOnline.forEach { host ->
                fleetDao.resolveIncident(host, "NODE_OFFLINE", now)
            }
        }

        val openAlerts = runCatching { AppGraph.db.fleetDao().countOpenIncidents() }.getOrDefault(0)
        val summaryText = "$onlineCount/${currentMap.size} UP" + if (openAlerts > 0) " · $openAlerts alert(s)" else ""
        prefs.setFleetWatchdogSnapshot(summaryText, now)
        runCatching { MimiFleetWidgetProvider.refreshAll(applicationContext) }

        if (diff.isBaseline) return Result.success()

        if (diff.wentOffline.isNotEmpty()) {
            notifyTransition(
                nodes = diff.wentOffline.mapNotNull { FleetRegistry.byHostname(it) },
                wentOffline = true,
                onlineTotal = onlineCount,
                fleetTotal = currentMap.size,
            )
        }
        if (diff.cameOnline.isNotEmpty()) {
            notifyTransition(
                nodes = diff.cameOnline.mapNotNull { FleetRegistry.byHostname(it) },
                wentOffline = false,
                onlineTotal = onlineCount,
                fleetTotal = currentMap.size,
            )
        }
        return Result.success()
    }

    private fun fetchCollectorSnapshot(url: String): Map<String, Pair<Boolean, Long>>? = runCatching<Map<String, Pair<Boolean, Long>>?> {
        val req = Request.Builder().url(url).get().build()
        AppGraph.http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val root = JSONObject(resp.body?.string().orEmpty())
            val nodesObj = root.optJSONObject("nodes") ?: return@runCatching null
            val out = LinkedHashMap<String, Pair<Boolean, Long>>()
            val keys = nodesObj.keys()
            while (keys.hasNext()) {
                val host = keys.next()
                val item = nodesObj.optJSONObject(host) ?: continue
                out[host] = item.optBoolean("online", false) to item.optLong("latencyMs", 0L)
            }
            out
        }
    }.getOrNull()

    private fun notifyTransition(
        nodes: List<FleetNode>,
        wentOffline: Boolean,
        onlineTotal: Int,
        fleetTotal: Int,
    ) {
        if (nodes.isEmpty()) return
        val first = nodes.first()
        val title = if (wentOffline) {
            if (nodes.size == 1) "Fleet Alert: ${first.hostname} went OFFLINE"
            else "Fleet Alert: ${nodes.size} nodes went OFFLINE"
        } else {
            if (nodes.size == 1) "Fleet Recovery: ${first.hostname} is back ONLINE"
            else "Fleet Recovery: ${nodes.size} nodes back ONLINE"
        }
        val namesSummary = nodes.take(5).joinToString(", ") { n ->
            if (n.primaryResident.equals(n.hostname, ignoreCase = true)) n.hostname
            else "${n.hostname} (${n.primaryResident})"
        } + if (nodes.size > 5) " +${nodes.size - 5} more" else ""
        val body = "$namesSummary • Constellation: $onlineTotal/$fleetTotal online"

        val investigateIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_INVESTIGATE_NODE, first.hostname)
        }
        val contentPending = PendingIntent.getActivity(
            applicationContext,
            (first.hostname + wentOffline).hashCode(),
            investigateIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(applicationContext, MimiAiApp.CHANNEL_FLEET_WATCHDOG)
            .setSmallIcon(R.drawable.ic_stat_mimi)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (wentOffline) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(contentPending)

        if (wentOffline) {
            builder.addAction(
                R.drawable.ic_stat_mimi,
                "Investigate with Mimi",
                contentPending,
            )
        }

        val notifId = NOTIF_BASE_ID + (if (wentOffline) 1 else 2) + (first.hostname.hashCode() and 0xFF)
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java).notify(notifId, builder.build())
        }
    }
}
