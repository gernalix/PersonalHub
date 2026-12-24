package com.gernalix.personalhub.core.database

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executors

/** Keep the launcher's bindings. Replace their RemoteViews and PendingIntents from this APK. */
abstract class ProfileWidgetProvider : AppWidgetProvider() {
    final override fun onReceive(context: Context, intent: Intent) {
        val refresh = when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED -> true
            AppWidgetManager.ACTION_APPWIDGET_UPDATE,
            AppWidgetManager.ACTION_APPWIDGET_RESTORED,
            AppWidgetManager.ACTION_APPWIDGET_DELETED -> false
            else -> return super.onReceive(context, intent)
        }
        val app = context.applicationContext
        val pending = goAsync()
        // Keep restore -> update -> delete ordered, off the broadcast thread. The framework
        // calls onRestored before onUpdate for the new IDs in the same dispatch.
        broadcasts.execute {
            try {
                if (refresh) {
                    refreshBoundWidgets(app)
                } else if (DatabaseStartupGate.readyForWidgetUpdate(app)) {
                    super.onReceive(app, intent)
                }
            } catch (failure: Exception) {
                Log.w(javaClass.simpleName, "Widget recovery deferred: ${failure.javaClass.simpleName}")
            } finally {
                pending?.finish()
            }
        }
    }

    /** Also used by foreground recovery when Android missed or deferred a broadcast. */
    fun refreshBoundWidgets(context: Context) {
        val app = context.applicationContext
        try {
            val manager = AppWidgetManager.getInstance(app)
            val ids = manager.getAppWidgetIds(ComponentName(app, javaClass))
            if (ids.isNotEmpty() && DatabaseStartupGate.readyForWidgetUpdate(app)) {
                onUpdate(app, manager, ids)
            }
        } catch (failure: Exception) {
            // A launcher failure for this provider must not skip the remaining providers.
            Log.w(javaClass.simpleName, "Widget refresh deferred: ${failure.javaClass.simpleName}")
        }
    }

    private companion object {
        val broadcasts = Executors.newSingleThreadExecutor { Thread(it, "personalhub-widgets") }
    }
}
