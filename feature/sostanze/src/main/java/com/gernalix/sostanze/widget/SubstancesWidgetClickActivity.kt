package com.gernalix.sostanze.widget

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
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.HubFeedback
import com.gernalix.sostanze.R
import com.gernalix.sostanze.data.SostanzeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class SubstancesWidgetClickActivity : ComponentActivity() {
    private val tap by viewModels<SubstancesWidgetTapModel>()
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        started = savedInstanceState?.getBoolean(STATE_STARTED) == true
        val appCtx = applicationContext
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finishWithoutAnimation()
            return
        }
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        val pending = tap.pending ?: if (started) null else tap.start(appWidgetId)
        if (pending == null) {
            // After process death the previous request may already have committed.
            finishWithoutAnimation()
            return
        }
        started = true

        lifecycleScope.launch {
            val message = when (val result = pending.await()) {
                null -> null
                is SubstancesWidgetTapResult.Recorded -> getString(R.string.recorded, result.title)
                SubstancesWidgetTapResult.Unavailable -> getString(R.string.widget_substances_unavailable)
                SubstancesWidgetTapResult.Failed -> getString(R.string.widget_substances_write_failed)
            }
            if (message == null) openConfiguration(appWidgetId)
            else HubFeedback.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
            finishWithoutAnimation()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTED, started)
    }

    private fun openConfiguration(appWidgetId: Int) {
        startActivity(Intent(this, SubstancesWidgetConfigureActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        const val STATE_STARTED = "substances-widget-tap-started"
    }
}

internal class SubstancesWidgetTapModel(application: Application) : AndroidViewModel(application) {
    var pending: Deferred<SubstancesWidgetTapResult?>? = null
        private set

    fun start(appWidgetId: Int): Deferred<SubstancesWidgetTapResult?> {
        pending?.let { return it }
        val app = getApplication<Application>()
        // A launcher tap must finish even if the transparent activity is dismissed.
        return widgetWrites.async {
            val result = try {
                // Resolve the binding and database in a single profile. Do not hold the
                // gate across suspending Room calls, which acquire it on their own thread.
                val (target, database) = DatabaseGate.access {
                    SubstancesWidgetPrefs.read(app, appWidgetId) to PersonalHubDatabase.get(app)
                }
                val substanceId = target ?: return@async null
                val outcome = SubstancesWidgetTapRunner(
                    repository = SostanzeRepository(database),
                    afterSuccessfulWrite = { HubAutoExport.request(app) },
                ).run(substanceId)
                if (outcome is SubstancesWidgetTapResult.Recorded && DatabaseGate.accessIfOpen {
                        PersonalHubDatabase.get(app) === database &&
                            SubstancesWidgetPrefs.read(app, appWidgetId) == substanceId
                    } != true
                ) SubstancesWidgetTapResult.Failed else outcome
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("SubstancesWidget", "Widget intake failed", error)
                SubstancesWidgetTapResult.Failed
            }
            try {
                SubstancesWidgetProvider.updateOne(app, appWidgetId)
            } catch (error: Exception) {
                Log.w("SubstancesWidget", "Widget refresh after intake failed", error)
            }
            result
        }.also { pending = it }
    }

    private companion object {
        val widgetWrites = CoroutineScope(Dispatchers.IO)
    }
}
