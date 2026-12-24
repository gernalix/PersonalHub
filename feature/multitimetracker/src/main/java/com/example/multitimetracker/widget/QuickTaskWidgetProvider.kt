// v471
package com.example.multitimetracker.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.example.multitimetracker.R
import com.gernalix.personalhub.core.database.ProfileWidgetProvider

class QuickSessionWidgetProvider : ProfileWidgetProvider() {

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

        @Synchronized
        private fun updateAllWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray
        ) {
            appWidgetIds.forEach { appWidgetId ->
                QuickSessionWidgetPrefs.register(context, appWidgetId)
                val rv = RemoteViews(context.packageName, R.layout.widget_quick_task)
                rv.setTextViewText(R.id.widgetLabel, context.getString(R.string.widget_quick_task_symbol))
                rv.setOnClickPendingIntent(R.id.widgetRoot, buildClickIntent(context, appWidgetId))
                appWidgetManager.updateAppWidget(appWidgetId, rv)
            }
        }

    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        QuickSessionWidgetPrefs.restore(context, oldWidgetIds, newWidgetIds)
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
}
