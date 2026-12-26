package com.chirasu.mimiai.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.widget.MimiFleetWidgetProvider
import com.chirasu.mimiai.worker.FleetWatchdogWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Re-schedules Mimi-AI's background Overseer workers (Fleet Watchdog + PQC Auto-Sync) and
 * refreshes the home-screen Constellation widget automatically after phone reboot or app update
 * on Pixel 11 Pro XL and Samsung Galaxy S25 Ultra.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                AppGraph.init(appCtx)
                val prefs = AppGraph.preferences
                val watchdogOn = prefs.fleetWatchdogEnabled.first()
                val watchdogMin = prefs.fleetWatchdogIntervalMin.first()
                FleetWatchdogWorker.syncSchedule(appCtx, watchdogOn, watchdogMin)

                runCatching {
                    val autoSyncOn = prefs.pqcAutoSyncEnabled.first()
                    val peerId = prefs.pqcSyncPeerId.first()
                    com.chirasu.mimiai.worker.PqcAutoSyncWorker.syncSchedule(appCtx, autoSyncOn && peerId.isNotBlank())
                }
                runCatching { MimiFleetWidgetProvider.refreshAll(appCtx) }
            } finally {
                pending.finish()
            }
        }
    }
}
