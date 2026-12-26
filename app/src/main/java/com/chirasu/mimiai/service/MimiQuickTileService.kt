package com.chirasu.mimiai.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.network.TailnetGuard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Android Quick Settings Tile showing live Constellation / Tailnet status and 1-tap launch
 * straight into Mimi-AI (opens Fleet if open alerts exist, else Quick Chat).
 */
class MimiQuickTileService : TileService() {

    private var hasOpenAlerts = false

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.let { tile ->
            val tailnetOn = runCatching { TailnetGuard.refreshStatus(this).isConnectedOrReachable }.getOrDefault(false)
            val summary = runCatching { runBlocking { AppGraph.preferences.fleetWatchdogLastSummary.first() } }.getOrDefault("")
            val openAlerts = runCatching { runBlocking { AppGraph.db.fleetDao().countOpenIncidents() } }.getOrDefault(0)
            hasOpenAlerts = openAlerts > 0

            tile.state = if (tailnetOn || openAlerts > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = if (openAlerts > 0) "Mimi · $openAlerts Alert${if (openAlerts > 1) "s" else ""}" else "Mimi-AI"
            if (Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = when {
                    openAlerts > 0 -> "Tap to inspect Fleet"
                    summary.isNotBlank() -> summary.take(26)
                    tailnetOn -> "Tailnet ON · Chat"
                    else -> "Offline · Local AI"
                }
            }
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TAB, if (hasOpenAlerts) MainActivity.TARGET_FLEET else MainActivity.TARGET_CHAT)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                777,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
