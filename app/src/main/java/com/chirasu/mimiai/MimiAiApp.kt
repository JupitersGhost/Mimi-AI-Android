package com.chirasu.mimiai

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.chirasu.mimiai.util.SpeechOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MimiAiApp : Application(), DefaultLifecycleObserver {
    companion object {
        @Volatile var isForeground: Boolean = false
            private set
        @Volatile var lastBackgroundedAtMs: Long = 0L
            private set

        const val CHANNEL_GENERATION = "mimi_generation"
        const val CHANNEL_REPLIES = "mimi_replies"
        const val CHANNEL_FLEET_WATCHDOG = "mimi_fleet_watchdog"
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        // Qualified: DefaultLifecycleObserver also declares onCreate, so bare `super` is ambiguous.
        super<Application>.onCreate()
        AppGraph.init(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        createNotificationChannels()
        appScope.launch {
            AppGraph.seed()
            AppGraph.clearStaleStreaming()
            AppGraph.repairModeEffortInherit()
            AppGraph.repairNetworkDefaults()
            AppGraph.refreshBuiltInPrompts()
            // Start RouteMonitor AFTER seeding/repairs finish so cold launches never race an empty route table.
            AppGraph.routeMonitor.start()
            if (!isForeground) {
                launch { runCatching { AppGraph.routeMonitor.checkAll() } }
            }
            // Register live Tailnet/VPN network callbacks so turning Tailscale on or switching
            // Wi-Fi <-> 5G immediately invalidates stale SSH/PQC pools and refreshes routes.
            com.chirasu.mimiai.network.TailnetGuard.register(this@MimiAiApp) {
                appScope.launch {
                    runCatching { com.chirasu.mimiai.network.FleetSshPool.invalidateAll() }
                    runCatching { AppGraph.pqcTunnels.invalidateAll() }
                    runCatching { AppGraph.routeMonitor.checkAll(force = true) }
                    runCatching { com.chirasu.mimiai.widget.MimiFleetWidgetProvider.refreshAll(this@MimiAiApp) }
                    runCatching {
                        val autoSync = AppGraph.preferences.pqcAutoSyncEnabled.first()
                        val peerId = AppGraph.preferences.pqcSyncPeerId.first()
                        if (autoSync && peerId.isNotBlank()) {
                            com.chirasu.mimiai.worker.PqcAutoSyncWorker.triggerNow(this@MimiAiApp)
                        }
                    }
                }
            }
            // Older builds stored the fleet SSH password in plaintext; encrypt it in place.
            runCatching { AppGraph.preferences.migrateFleetPasswordEncryption() }
            runCatching { AppGraph.pruneAvatars(this@MimiAiApp) }
            // Warm the TTS engine so the voice list is populated before Settings is opened.
            val engine = AppGraph.preferences.ttsEngine.first()
            withContext(Dispatchers.Main) { SpeechOutput.init(this@MimiAiApp, engine) }
            
            // Project Resonance: Schedule Background Memory RAG Extraction
            val memWork = androidx.work.PeriodicWorkRequestBuilder<com.chirasu.mimiai.service.AutoMemoryWorker>(
                1, java.util.concurrent.TimeUnit.HOURS
            ).build()
            androidx.work.WorkManager.getInstance(this@MimiAiApp)
                .enqueueUniquePeriodicWork("AutoMemoryExtraction", androidx.work.ExistingPeriodicWorkPolicy.KEEP, memWork)

            // Proactive Fleet Watchdog: synchronize WorkManager schedule with user preferences
            runCatching {
                val watchdogEnabled = AppGraph.preferences.fleetWatchdogEnabled.first()
                val watchdogMin = AppGraph.preferences.fleetWatchdogIntervalMin.first()
                com.chirasu.mimiai.worker.FleetWatchdogWorker.syncSchedule(this@MimiAiApp, watchdogEnabled, watchdogMin)
            }

            // Automatic Pixel <-> S25 Ultra PQC Mirror Sync schedule
            runCatching {
                val autoSync = AppGraph.preferences.pqcAutoSyncEnabled.first()
                val peerId = AppGraph.preferences.pqcSyncPeerId.first()
                com.chirasu.mimiai.worker.PqcAutoSyncWorker.syncSchedule(this@MimiAiApp, autoSync && peerId.isNotBlank())
            }
            // Start event-driven Tailnet ntfy push listener (auto-idles when no topic URL is set)
            runCatching { com.chirasu.mimiai.network.CollectorStreamClient.ensureNtfyAlertListener(this@MimiAiApp) }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        isForeground = true
        com.chirasu.mimiai.network.TailnetGuard.refreshStatus(this)
        // Refresh immediately on return instead of waiting out the background idle delay.
        appScope.launch { runCatching { AppGraph.routeMonitor.checkAll() } }
    }

    override fun onStop(owner: LifecycleOwner) {
        isForeground = false
        lastBackgroundedAtMs = System.currentTimeMillis()
        com.chirasu.mimiai.crypto.BiometricGate.clearSession()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_MODERATE) {
            appScope.launch { AppGraph.localGguf.handleMemoryTrim(level) }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_GENERATION,
                "Active replies",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shown while a character is generating a response." }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_REPLIES,
                "Completed replies",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Notifies you when a character finishes replying in the background." }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_FLEET_WATCHDOG,
                "Fleet Watchdog Alerts",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Alerts when a Constellation Tailnet node goes offline or comes back online." }
        )
    }
}
