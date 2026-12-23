// v471
// v349
@file:android.annotation.SuppressLint("MissingPermission")

package com.example.multitimetracker.widget

import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.ui.HubFeedback

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * A tiny transparent Activity used as a reliable place to trigger haptics and toast.
 * Some launchers/ROMs suppress Toast/Vibration when triggered from an AppWidgetProvider.
 */
class QuickSessionWidgetClickActivity : ComponentActivity() {
    private val tap by viewModels<QuickSessionWidgetTapModel>()
    private var started = false

    companion object {
        private const val STATE_STARTED = "quick-session-widget-tap-started"

        private fun vibrateStrong(context: Context) {
            runCatching {
                val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }

                if (vibrator?.hasVibrator() == true) {
                    vibrator.vibrate(VibrationEffect.createOneShot(60, 255))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        started = savedInstanceState?.getBoolean(STATE_STARTED) == true
        if (DatabaseStartupGate.blockIfNotReady(this)) return

        val appCtx = applicationContext
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val pending = tap.pending ?: if (started) null else tap.start(appWidgetId)
        if (pending == null) {
            // After process death the previous tap may already have committed.
            finishWithoutAnimation()
            return
        }
        started = true

        lifecycleScope.launch {
            val message = when (pending.await()) {
                is QuickSessionRunner.Result.Success -> {
                    vibrateStrong(appCtx)
                    startActivity(Intent(appCtx, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                    R.string.quick_session_started
                }
                is QuickSessionRunner.Result.Failure -> R.string.quick_session_start_failed
                QuickSessionRunner.Result.Unavailable -> R.string.widget_quick_event_unavailable
            }
            HubFeedback.makeText(appCtx, getString(message), Toast.LENGTH_SHORT).show()
            finishWithoutAnimation()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTED, started)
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
}

internal class QuickSessionWidgetTapModel(application: Application) : AndroidViewModel(application) {
    var pending: Deferred<QuickSessionRunner.Result>? = null
        private set

    fun start(appWidgetId: Int): Deferred<QuickSessionRunner.Result> {
        val app = getApplication<Application>()
        // The tap remains valid if Android dismisses the transparent activity during the write.
        return widgetWrites.async { QuickSessionRunner.run(app, appWidgetId) }.also { pending = it }
    }

    private companion object {
        val widgetWrites = CoroutineScope(Dispatchers.IO)
    }
}
