package com.chirasu.mimiai.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.R
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.worker.FleetWatchdogWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Android Home-Screen Widget showing Mimi-AI's live Tailnet + PQC + Route health status
 * with 1-tap shortcuts straight into **Chat**, **Knowledge Vault**, and **Fleet**.
 */
class MimiFleetWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_REFRESH) {
            runCatching { FleetWatchdogWorker.runNow(context.applicationContext) }
            refreshAll(context.applicationContext)
        }
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "com.chirasu.mimiai.ACTION_WIDGET_REFRESH"

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, MimiFleetWidgetProvider::class.java))
            for (id in ids) updateWidget(context, mgr, id)
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, appWidgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_mimi_fleet)
            val tailnet = runCatching { TailnetGuard.refreshStatus(context) }.getOrNull()
            val onlineCount = runCatching {
                AppGraph.routeMonitor.statuses.value.values.count { it == RouteMonitor.Status.ONLINE }
            }.getOrDefault(0)
            val watchdogSummary = runCatching {
                runBlocking { AppGraph.preferences.fleetWatchdogLastSummary.first() }
            }.getOrDefault("")
            val openIncidents = runCatching {
                runBlocking { AppGraph.db.fleetDao().countOpenIncidents() }
            }.getOrDefault(0)

            val statusLine = buildString {
                append(if (tailnet?.isConnectedOrReachable == true) "Tailnet ON" else "Offline")
                if (watchdogSummary.isNotBlank()) {
                    append(" · $watchdogSummary")
                } else {
                    append(" · $onlineCount AI routes")
                }
                if (openIncidents > 0) {
                    append(" · ⚠ $openIncidents alert${if (openIncidents > 1) "s" else ""}")
                }
            }
            views.setTextViewText(R.id.widget_status_line, statusLine)

            val refreshIntent = Intent(context, MimiFleetWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_REFRESH
            }
            val refreshPi = PendingIntent.getBroadcast(
                context,
                104,
                refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_status_line, refreshPi)

            views.setOnClickPendingIntent(
                R.id.widget_btn_chat,
                launchPendingIntent(context, 101, MainActivity.TARGET_CHAT),
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_vault,
                launchPendingIntent(context, 102, MainActivity.TARGET_VAULT),
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_fleet,
                launchPendingIntent(context, 103, MainActivity.TARGET_FLEET),
            )
            mgr.updateAppWidget(appWidgetId, views)
        }

        private fun launchPendingIntent(context: Context, reqCode: Int, target: String): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_TAB, target)
            }
            return PendingIntent.getActivity(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
