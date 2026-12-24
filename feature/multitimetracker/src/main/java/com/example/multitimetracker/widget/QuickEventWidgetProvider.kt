package com.example.multitimetracker.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.R
import com.example.multitimetracker.core.quickevent.DefaultQuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.gernalix.personalhub.core.database.ProfileWidgetProvider

class QuickEventWidgetProvider : ProfileWidgetProvider() {
    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        QuickEventWidgetPrefs.restore(context, oldWidgetIds, newWidgetIds)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context.applicationContext, manager, appWidgetIds)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        QuickEventWidgetPrefs.delete(context.applicationContext, appWidgetIds)
    }

    companion object {
        internal const val ACTION_EVENTS_CHANGED = "com.example.multitimetracker.ACTION_EVENTS_CHANGED"

        @Synchronized
        fun updateWidgets(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
            appWidgetIds.forEach { appWidgetId ->
                manager.updateAppWidget(appWidgetId, buildViews(context, appWidgetId))
            }
        }

        fun updateOne(context: Context, appWidgetId: Int) {
            val manager = AppWidgetManager.getInstance(context)
            updateWidgets(context.applicationContext, manager, intArrayOf(appWidgetId))
        }

        private fun buildViews(context: Context, appWidgetId: Int): RemoteViews = try {
            configuredViews(context, appWidgetId)
        } catch (failure: Exception) {
            Log.w("QuickEventWidget", "Widget needs recovery: ${failure.javaClass.simpleName}")
            // A transient failure must never replace a saved target with a new selection.
            RemoteViews(context.packageName, R.layout.widget_quick_event).apply {
                val label = context.getString(R.string.widget_quick_event_refresh)
                setTextViewText(R.id.widgetQuickEventLabel, label)
                setContentDescription(R.id.widgetQuickEventLabel, label)
                setOnClickPendingIntent(R.id.widgetQuickEventRoot, PendingIntent.getActivity(
                    context, appWidgetId, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ))
            }
        }

        private fun configuredViews(context: Context, appWidgetId: Int): RemoteViews {
            val target = QuickEventWidgetPrefs.read(context, appWidgetId)
            val resolvedLabel = target?.let { labelFor(context, it) }
            val unavailable = target != null && resolvedLabel == null
            val label = resolvedLabel ?: context.getString(
                if (unavailable) R.string.widget_quick_event_unavailable else R.string.widget_quick_event_configure
            )
            return RemoteViews(context.packageName, R.layout.widget_quick_event).apply {
                setTextViewText(R.id.widgetQuickEventLabel, label)
                setContentDescription(R.id.widgetQuickEventLabel, label)
                setOnClickPendingIntent(
                    R.id.widgetQuickEventRoot,
                    if (target == null || unavailable) configureIntent(context, appWidgetId) else clickIntent(context, appWidgetId)
                )
            }
        }

        private fun labelFor(context: Context, target: QuickEventTarget): String? {
            return DefaultQuickEventCore(context).readWidgetTargetTitle(target)
                ?.ifBlank { context.getString(R.string.widget_quick_event_untitled) }
        }

        private fun configureIntent(context: Context, appWidgetId: Int): PendingIntent {
            val intent = Intent(context, QuickEventWidgetConfigureActivity::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun clickIntent(context: Context, appWidgetId: Int): PendingIntent {
            val intent = Intent(context, QuickEventWidgetClickActivity::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            return PendingIntent.getActivity(
                context,
                appWidgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
