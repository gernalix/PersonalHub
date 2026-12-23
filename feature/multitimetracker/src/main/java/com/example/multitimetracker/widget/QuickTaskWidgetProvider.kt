// v471
package com.example.multitimetracker.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.example.multitimetracker.R

class QuickSessionWidgetProvider : AppWidgetProvider() {

    companion object {
        // Dynamic receiver inside the app uses this to refresh UI when the widget writes a new snapshot.
        const val ACTION_SNAPSHOT_CHANGED = "com.example.multitimetracker.ACTION_SNAPSHOT_CHANGED"

        private fun buildClickIntent(context: Context, appWidgetId: Int): PendingIntent {
            // Use a tiny transparent Activity to reliably run the quick-session logic + haptics + toast,
            // then open the app focused on the created session.
            val intent = Intent(context, QuickSessionWidgetClickActivity::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun updateAllWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray
        ) {
            appWidgetIds.forEach { appWidgetId ->
                QuickSessionWidgetPrefs.register(context, appWidgetId)
                val rv = RemoteViews(context.packageName, R.layout.widget_quick_task)
                rv.setOnClickPendingIntent(R.id.widgetRoot, buildClickIntent(context, appWidgetId))
                appWidgetManager.updateAppWidget(appWidgetId, rv)
            }
        }

    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(AppWidgetManager.ACTION_APPWIDGET_UPDATE, AppWidgetManager.ACTION_APPWIDGET_DELETED)) {
            val pending = goAsync()
            Thread {
                try { super.onReceive(context.applicationContext, intent) } finally { pending.finish() }
            }.start()
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        QuickSessionWidgetPrefs.delete(context, appWidgetIds)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateAllWidgets(context, appWidgetManager, appWidgetIds)
    }

    // No onReceive logic needed: click is handled by QuickSessionWidgetClickActivity.
}
