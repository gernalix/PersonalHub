package com.gernalix.personalhub.soldi

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceRecurrenceOverride
import com.gernalix.personalhub.core.database.capsules.soldi.RecurrenceDraft
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import com.gernalix.personalhub.soldi.capsules.playsubscriptions.PlaySubscriptionJson
import com.gernalix.personalhub.soldi.capsules.playsubscriptions.PlaySubscriptionStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinanceReminderSchedulerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val profile get() = DatabaseProfiles.activeProfileId(context)
    private val now = Instant.parse("2027-01-10T07:00:00Z")
    private val utc = ZoneId.of("UTC")

    @Test fun replacingLegacyAlarmsKeepsDistinctTransactionsAndRespectsDeletionAndEdits() = database { finance ->
        val due = now.plusSeconds(3600)
        val first = TransactionDraft(transactionUuid = "Aa", title = "First", amount = "-1", reminderAt = due.toString())
        val second = first.copy(transactionUuid = "BB", title = "Second")
        val firstId = finance.saveTransaction(first)
        val secondId = finance.saveTransaction(second)
        val oldKey = "transaction:Aa"
        assertEquals(oldKey.hashCode(), "transaction:BB".hashCode())
        val legacy = PendingIntent.getBroadcast(
            context, oldKey.hashCode(),
            Intent(context, FinanceReminderReceiver::class.java).setAction("com.gernalix.personalhub.soldi.REMINDER"),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val manager = context.getSystemService(AlarmManager::class.java)!!
        manager.set(AlarmManager.RTC_WAKEUP, due.toEpochMilli(), legacy)
        context.getSharedPreferences("soldi_alarm_keys", Context.MODE_PRIVATE)
            .edit().putStringSet("keys", setOf(oldKey)).commit()

        assertTrue(FinanceReminderScheduler.reconcile(context, now, utc))
        assertEquals(setOf("transaction:Aa", "transaction:BB"), scheduled().map { it.key }.toSet())
        val original = scheduled().single { it.key == oldKey }
        finance.deleteTransaction(secondId)
        finance.saveTransaction(first.copy(id = firstId, title = "Edited", reminderAt = due.plusSeconds(60).toString()))
        assertTrue(FinanceReminderScheduler.reconcile(context, now, utc))

        val updated = scheduled().single()
        assertEquals(oldKey, updated.key)
        assertEquals(due.plusSeconds(60).toEpochMilli(), updated.atMs)
        assertNull(FinanceReminderScheduler.currentTitle(context, original, due.plusSeconds(120), utc))
        assertNull(FinanceReminderScheduler.currentTitle(context, updated, due, utc))
        assertNull(FinanceReminderScheduler.currentTitle(context, updated.copy(profile = "another-profile"), due.plusSeconds(120), utc))
        assertEquals("Edited", FinanceReminderScheduler.currentTitle(context, updated, due.plusSeconds(120), utc))

        // A replan after the deadline should leave Android's inexact delivery queued.
        assertTrue(FinanceReminderScheduler.reconcile(context, due.plusSeconds(120), utc))
        assertEquals(updated, scheduled().single())
    }

    @Test fun recurrenceUsesCurrentZoneAndSkipsAnExcludedOccurrence() = database { finance ->
        val db = PersonalHubDatabase.get(context)
        val transaction = finance.saveTransaction(TransactionDraft(title = "Seed", amount = "-1"))
        val accountId = requireNotNull(db.financeDao().transaction(transaction)).accountId
        val occurrence = LocalDate.of(2028, 2, 28)
        val days = ChronoUnit.DAYS.between(now.atZone(utc).toLocalDate(), occurrence).toInt()
        val draft = RecurrenceDraft(
            title = "Monthly", amount = "-1", currency = "DKK", accountId = accountId,
            startDate = occurrence.toString(), endDate = occurrence.toString(), dayOfMonth = occurrence.dayOfMonth,
            reminderDaysBefore = days,
        )
        val id = finance.saveRecurrence(draft)
        assertTrue(FinanceReminderScheduler.reconcile(context, now, utc))
        val original = scheduled().single()
        assertEquals("recurrence:$id:$occurrence", original.key)
        assertEquals(now.plusSeconds(7200).toEpochMilli(), original.atMs)

        val copenhagen = ZoneId.of("Europe/Copenhagen")
        assertTrue(FinanceReminderScheduler.reconcile(context, now, copenhagen))
        val moved = scheduled().single()
        assertEquals(now.plusSeconds(3600).toEpochMilli(), moved.atMs)
        val afterDelivery = now.plusSeconds(10_800)
        assertNull(FinanceReminderScheduler.currentTitle(context, original, afterDelivery, copenhagen))
        assertEquals("Monthly", FinanceReminderScheduler.currentTitle(context, moved, afterDelivery, copenhagen))

        db.financeDao().put(FinanceRecurrenceOverride(id, occurrence.toString(), skipped = true))
        assertNull(FinanceReminderScheduler.currentTitle(context, moved, afterDelivery, copenhagen))
        assertTrue(FinanceReminderScheduler.reconcile(context, now, copenhagen))
        assertTrue(scheduled().isEmpty())
    }

    @Test fun playRenewalUsesCurrentCatalogAndRejectsAnOldDeliveryAfterRemindersAreDisabled() = database {
        val store = PlaySubscriptionStore(context)
        val rows = PlaySubscriptionJson.parse("""
            [{"doc":{"documentType":"Subscription","title":"Example Music"},"state":"ACTIVE","pricing":[],"renewalDate":"2027-01-11T12:00:00Z"}]
        """.trimIndent())
        store.import(rows, now)
        store.update { it.copy(reminders = true, reminderDays = 1) }
        assertTrue(FinanceReminderScheduler.reconcile(context, now, utc))
        val alarm = scheduled().single()
        assertEquals("play:${rows.single().key}:2027-01-11", alarm.key)
        val afterDelivery = now.plusSeconds(10_800)
        assertEquals("Example Music", FinanceReminderScheduler.currentTitle(context, alarm, afterDelivery, utc))

        store.update { it.copy(reminders = false) }
        assertNull(FinanceReminderScheduler.currentTitle(context, alarm, afterDelivery, utc))
        assertTrue(FinanceReminderScheduler.reconcile(context, now, utc))
        assertTrue(scheduled().isEmpty())
    }

    private fun scheduled(): List<FinanceReminderAlarm> {
        val manager = context.getSystemService(AlarmManager::class.java)!!
        return shadowOf(manager).scheduledAlarms.map { alarm ->
            requireNotNull(FinanceReminderAlarm.fromUri(shadowOf(requireNotNull(alarm.operation)).savedIntent.data))
        }
    }

    private fun database(block: suspend (FinanceCapsule) -> Unit) = runBlocking {
        PersonalHubDatabase.resetForTests()
        val db = PersonalHubDatabase.get(context)
        try {
            block(FinanceCapsule(db))
        } finally {
            PersonalHubDatabase.resetForTests()
            context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        }
    }
}
