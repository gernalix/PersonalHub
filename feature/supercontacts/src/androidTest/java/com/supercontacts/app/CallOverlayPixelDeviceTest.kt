package com.supercontacts.app

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactsRepository
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallOverlayPixelDeviceTest {
    @Test fun blankEventsKeepTheResolvedCallerAndIdleRemovesTheWindow() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.supercontacts.app.test")
        check(Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL == "Pixel 8a")
        check(Build.VERSION.SDK_INT >= 29)
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
        check(Settings.canDrawOverlays(context)) { "Grant overlay access to the isolated QA package before running" }

        val repository = ContactsRepository(PersonalHubDatabase.get(context))
        val name = "QA Caller ${UUID.randomUUID().toString().take(8)}"
        val number = "+45 12 34 56 78"
        val contact = repository.createContact(ContactInput(name = name, phone = number))
        val receiver = CallStateReceiver()

        fun send(state: String, incomingNumber: String? = null) {
            val intent = Intent(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
                .putExtra(TelephonyManager.EXTRA_STATE, state)
            @Suppress("DEPRECATION")
            if (incomingNumber != null) intent.putExtra(TelephonyManager.EXTRA_INCOMING_NUMBER, incomingNumber)
            receiver.onReceive(context, intent)
        }
        fun callerVisible(): Boolean {
            var visible = false
            instrumentation.runOnMainSync {
                visible = WindowInspector.getGlobalWindowViews().any { it.isAttachedToWindow && containsText(it, name) }
            }
            return visible
        }

        try {
            instrumentation.runOnMainSync {
                send(TelephonyManager.EXTRA_STATE_RINGING, number)
                send(TelephonyManager.EXTRA_STATE_RINGING)
            }
            val deadline = SystemClock.elapsedRealtime() + 6_000
            while (!callerVisible() && SystemClock.elapsedRealtime() < deadline) delay(40)
            assertTrue("The Android overlay window shows the resolved caller", callerVisible())

            instrumentation.runOnMainSync { send(TelephonyManager.EXTRA_STATE_OFFHOOK) }
            assertTrue("An empty OFFHOOK event preserves the caller window", callerVisible())

            instrumentation.runOnMainSync { send(TelephonyManager.EXTRA_STATE_IDLE) }
            val closedBy = SystemClock.elapsedRealtime() + 2_000
            while (callerVisible() && SystemClock.elapsedRealtime() < closedBy) delay(40)
            assertFalse("The IDLE event removes the caller window", callerVisible())
        } finally {
            instrumentation.runOnMainSync { send(TelephonyManager.EXTRA_STATE_IDLE) }
            repository.deleteContact(contact)
        }
    }

    private fun containsText(view: View, text: String): Boolean = when {
        view is TextView -> view.text.toString() == text
        view is ViewGroup -> (0 until view.childCount).any { containsText(view.getChildAt(it), text) }
        else -> false
    }
}
