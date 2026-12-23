package com.gernalix.personalhub.soldi

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FinanceReminderPixelDeviceTest {
    @Test fun restoreWorkerSchedulesARealAlarmThatPostsTheReminder() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.soldi.test")
        check(Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
        check(HubNotificationPlatform.canPost(context)) { "Grant QA package notification permission before running" }

        val db = PersonalHubDatabase.get(context)
        db.openHelper.writableDatabase
        val finance = FinanceCapsule(db)
        val uuid = UUID.randomUUID().toString()
        val at = Instant.now().plusSeconds(12)
        val tag = FinanceReminderAlarm(DatabaseProfiles.activeProfileId(context), "transaction:$uuid", at.toEpochMilli())
            .uri().toString()
        val manager = context.getSystemService(NotificationManager::class.java)!!
        val transaction = finance.saveTransaction(TransactionDraft(
            transactionUuid = uuid, title = "QA Soldi Reminder", amount = "-1", reminderAt = at.toString(),
        ))
        try {
            FinanceBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

            val deadline = SystemClock.elapsedRealtime() + 55_000
            var posted = manager.activeNotifications.firstOrNull { it.tag == tag }
            while (posted == null && SystemClock.elapsedRealtime() < deadline) {
                delay(250)
                posted = manager.activeNotifications.firstOrNull { it.tag == tag }
            }
            assertNotNull("The restored Android alarm delivered a notification", posted)
            assertEquals("QA Soldi Reminder", posted?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        } finally {
            manager.cancel(tag, 0)
            finance.deleteTransaction(transaction)
        }
    }
}
