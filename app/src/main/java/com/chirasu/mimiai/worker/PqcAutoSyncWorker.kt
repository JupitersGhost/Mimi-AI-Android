package com.chirasu.mimiai.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.util.TailnetSyncManager
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Automatic background PQC Mirror Sync worker keeping Pixel 11 Pro XL and Samsung Galaxy S25 Ultra
 * continuously converged (chats, memories, Knowledge Vault, SSH TOFU pins, node accounts, playbooks)
 * whenever the Tailnet relay host is reachable.
 */
class PqcAutoSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val UNIQUE_WORK_NAME = "mimi_pqc_auto_sync_periodic"

        fun syncSchedule(context: Context, enabled: Boolean, intervalMinutes: Int = 30) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val safeMinutes = intervalMinutes.coerceIn(15, 240).toLong()
            val req = PeriodicWorkRequestBuilder<PqcAutoSyncWorker>(safeMinutes, TimeUnit.MINUTES)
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

        fun triggerNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<PqcAutoSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueue(req)
        }
    }

    override suspend fun doWork(): Result {
        val prefs = AppGraph.preferences
        if (!prefs.pqcAutoSyncEnabled.first()) return Result.success()
        val peerId = prefs.pqcSyncPeerId.first().trim()
        if (peerId.isBlank()) return Result.success()

        // Skip silently when Tailnet is not connected to save battery
        val tailnet = TailnetGuard.refreshStatus(applicationContext)
        if (!tailnet.isConnectedOrReachable) return Result.success()

        val relayHost = prefs.syncHost.first().trim().ifBlank { "demo-lab" }
        val node = FleetRegistry.byHostname(relayHost) ?: return Result.success()

        return runCatching {
            TailnetSyncManager.mirrorSyncPqc(
                context = applicationContext,
                node = node,
                peerDeviceId = peerId,
                prefs = prefs,
            )
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }
}
