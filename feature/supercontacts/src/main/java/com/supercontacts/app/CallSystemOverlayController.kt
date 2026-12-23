package com.supercontacts.app

import android.annotation.SuppressLint
import androidx.core.net.toUri
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.MainThread
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.supercontacts.app.data.repository.CallOverlayContactMatch
import com.supercontacts.app.data.repository.AppContainer
import com.supercontacts.app.data.repository.ContactDeepLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class CallOverlayRequestGate {
    private var generation = 0L

    @Synchronized
    fun begin(): Long = ++generation

    @Synchronized
    fun invalidate() {
        generation += 1
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation
}

// Process-owned window uses only applicationContext and is removed and cleared by dismissCurrent.
@SuppressLint("StaticFieldLeak")
object CallSystemOverlayController {
    private const val TAG = "SC_CallOverlay"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requestGate = CallOverlayRequestGate()
    private val session = CallOverlaySession()
    private var lookupJob: Job? = null
    private var overlayView: View? = null
    private var windowManager: WindowManager? = null

    @MainThread
    internal fun onPhoneState(context: Context, phase: CallOverlayPhase, phoneNumber: String?): Job? =
        when (val update = session.update(phase, phoneNumber)) {
            is CallOverlayUpdate.Show -> showCaller(context, update.phoneNumber)
            CallOverlayUpdate.Hide -> {
                clearOverlay()
                null
            }
            null -> null
        }

    @MainThread
    fun show(context: Context, phoneNumber: String?) {
        showCaller(context, phoneNumber)
    }

    private fun showCaller(context: Context, phoneNumber: String?): Job {
        val appContext = context.applicationContext
        clearOverlay()
        val requestToken = requestGate.begin()
        return scope.launch {
            if (!CallOverlayPermission.canDrawOverlays(appContext)) {
                if (requestGate.isCurrent(requestToken)) {
                    Log.w(TAG, "Cannot show system call overlay: SYSTEM_ALERT_WINDOW is not allowed")
                }
                return@launch
            }
            val match = phoneNumber?.takeIf { it.isNotBlank() }?.let { number ->
                withTimeoutOrNull(3_000) {
                    withContext(Dispatchers.IO) {
                        try {
                            if (DatabaseStartupGate.status(appContext).ready) {
                                AppContainer.contactsRepository(appContext).findContactForCallOverlay(number)
                            } else null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(TAG, "Call contact lookup unavailable: ${error.javaClass.simpleName}")
                            null
                        }
                    }
                }
            }
            if (!requestGate.isCurrent(requestToken)) return@launch
            showResolved(appContext, phoneNumber, match)
        }.also { lookupJob = it }
    }

    @MainThread
    fun dismiss() {
        session.dismiss()
        clearOverlay()
    }

    private fun clearOverlay() {
        requestGate.invalidate()
        lookupJob?.cancel()
        lookupJob = null
        dismissCurrent()
    }

    private fun showResolved(context: Context, phoneNumber: String?, match: CallOverlayContactMatch?) {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = createOverlayView(context, phoneNumber, match)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 72
        }
        runCatching {
            manager.addView(view, params)
            windowManager = manager
            overlayView = view
            Log.i(TAG, "System call overlay shown matched=${match != null}")
        }.onFailure { error ->
            Log.e(TAG, "Failed to show system call overlay", error)
        }
    }

    private fun dismissCurrent() {
        val current = overlayView ?: return
        runCatching {
            windowManager?.removeView(current)
        }.onFailure { error ->
            Log.w(TAG, "Failed to remove system call overlay", error)
        }
        overlayView = null
        windowManager = null
    }

    private fun createOverlayView(
        context: Context,
        phoneNumber: String?,
        match: CallOverlayContactMatch?,
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.rgb(35, 30, 46))
            elevation = dp(12).toFloat()
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), 0)
            addView(card)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = context.getString(com.supercontacts.app.R.string.call_overlay_title)
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeButton = Button(context).apply {
            text = "X"
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { dismiss() }
            contentDescription = context.getString(com.supercontacts.app.R.string.close)
        }
        header.addView(title)
        header.addView(closeButton)
        card.addView(header)

        TextView(context).apply {
            text = match?.displayName ?: phoneNumber?.takeIf { it.isNotBlank() }
                ?: context.getString(com.supercontacts.app.R.string.call_overlay_number_unknown)
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
            card.addView(this)
        }
        TextView(context).apply {
            text = match?.phone ?: context.getString(com.supercontacts.app.R.string.call_overlay_contact_not_found)
            setTextColor(Color.rgb(230, 222, 245))
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
            card.addView(this)
        }
        if (match != null && match.publicId.isNotBlank()) {
            Button(context).apply {
                text = context.getString(com.supercontacts.app.R.string.call_overlay_open_contact)
                minHeight = dp(48)
                setOnClickListener {
                    openContact(context, match.publicId)
                }
                card.addView(this)
            }
        }
        return root
    }

    private fun openContact(context: Context, publicId: String) {
        val uri = (ContactDeepLink.create(publicId)).toUri()
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(intent)
        Log.i(TAG, "Open contact requested from system call overlay")
    }
}
