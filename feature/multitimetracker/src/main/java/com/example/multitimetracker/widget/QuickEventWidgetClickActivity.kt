package com.example.multitimetracker.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.R
import com.example.multitimetracker.core.quickevent.DefaultQuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.example.multitimetracker.persistence.PersistentMutationTracker
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.ui.HubFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class QuickEventWidgetClickActivity : ComponentActivity() {
    private val tap by viewModels<QuickEventWidgetTapModel>()
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        started = savedInstanceState?.getBoolean(STATE_STARTED) == true
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finishWithoutAnimation()
            return
        }
        if (started && tap.pending == null) {
            // Process death can occur after the event was committed.
            finishWithoutAnimation()
            return
        }
        val pending = tap.start(appWidgetId)
        started = true

        lifecycleScope.launch {
            val message = when (val result = pending.await()) {
                is QuickEventWidgetTapResult.Recorded -> getString(R.string.quick_event_recorded, result.title)
                is QuickEventWidgetTapResult.NeedsInput -> {
                    openTimerForCompletion(result.target)
                    null
                }
                QuickEventWidgetTapResult.NotConfigured -> {
                    openConfiguration(appWidgetId)
                    null
                }
                QuickEventWidgetTapResult.Unavailable -> getString(R.string.widget_quick_event_unavailable)
                QuickEventWidgetTapResult.Failed -> getString(R.string.widget_quick_event_unconfirmed)
            }
            if (message != null) {
                HubFeedback.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            }
            finishWithoutAnimation()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTED, started)
    }

    private fun openConfiguration(appWidgetId: Int) {
        startActivity(Intent(this, QuickEventWidgetConfigureActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    private fun openTimerForCompletion(target: QuickEventTarget) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = QuickEventWidgetDeepLink.uriFor(target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
    }

    private fun finishWithoutAnimation() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private companion object {
        const val STATE_STARTED = "quick-event-widget-tap-started"
    }
}

internal class QuickEventWidgetTapModel(application: Application) : AndroidViewModel(application) {
    var pending: Deferred<QuickEventWidgetTapResult>? = null
        private set

    fun start(appWidgetId: Int): Deferred<QuickEventWidgetTapResult> {
        pending?.let { return it }
        val app = getApplication<Application>()
        // The write survives the transparent Activity even when the launcher dismisses it.
        return widgetWrites.async {
            val result = QuickEventWidgetTapRunner(
                core = DefaultQuickEventCore(app),
                audit = { _, _, _, _, _ -> },
                afterSuccessfulWrite = {
                    app.sendBroadcast(Intent(QuickEventWidgetProvider.ACTION_EVENTS_CHANGED).setPackage(app.packageName))
                    PersistentMutationTracker.requestExport(app)
                },
            ).runBound(app, appWidgetId)
            if (result !is QuickEventWidgetTapResult.NeedsInput && result != QuickEventWidgetTapResult.NotConfigured) {
                try {
                    QuickEventWidgetProvider.updateOne(app, appWidgetId)
                } catch (error: Exception) {
                    Log.w("QuickEventWidget", "Widget refresh failed: ${error.javaClass.simpleName}")
                }
            }
            result
        }.also { pending = it }
    }

    private companion object {
        val widgetWrites = CoroutineScope(Dispatchers.IO)
    }
}
