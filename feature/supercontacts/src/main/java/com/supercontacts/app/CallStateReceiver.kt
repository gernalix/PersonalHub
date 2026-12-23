package com.supercontacts.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import java.util.concurrent.atomic.AtomicBoolean

class CallStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val phase = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_RINGING -> CallOverlayPhase.RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> CallOverlayPhase.OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> CallOverlayPhase.IDLE
            else -> return
        }
        @Suppress("DEPRECATION")
        val phoneNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        val lookup = CallSystemOverlayController.onPhoneState(context, phase, phoneNumber) ?: return
        if (lookup.isCompleted) return
        val pending = goAsync() ?: return
        val handler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean()
        val finish = Runnable { if (finished.compareAndSet(false, true)) pending.finish() }
        // Database startup can be blocked by restore. Keep the receiver lifetime bounded.
        handler.postDelayed(finish, 4_000)
        lookup.invokeOnCompletion {
            handler.removeCallbacks(finish)
            finish.run()
        }
    }

    companion object {
        const val ACTION_CALL_OVERLAY = "com.supercontacts.app.action.CALL_OVERLAY"
        const val EXTRA_PHONE_NUMBER = "com.supercontacts.app.extra.PHONE_NUMBER"
    }
}
