package com.gernalix.personalhub.soldi.capsules.playsubscriptions

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.work.ListenableWorker
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

/** Internal Soldi entrypoint: persistence, parsing and sync remain owned by this capsule. */
internal object PlaySubscriptionsCapsule {
    @Composable
    fun Screen(onRequestNotifications: () -> Unit) = PlaySubscriptionsScreen(onRequestNotifications)

    data class Reminder(val key: String, val at: Instant)
    fun reminders(
        context: Context,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<Reminder> {
        val catalog = PlaySubscriptionStore(context).read()
        if (!catalog.reminders) return emptyList()
        val firstOccurrence = now.atZone(zone).toLocalDate().plusDays(catalog.reminderDays.toLong())
        return catalog.forecastSubscriptions.flatMap { subscription ->
            subscription.renewalDates(firstOccurrence, firstOccurrence.plusYears(1), zone).mapNotNull { occurrence ->
                val at = reminderTime(occurrence, catalog.reminderDays, zone)
                if (at.isAfter(now)) Reminder("play:${subscription.key}:$occurrence", at) else null
            }
        }
    }

    fun currentReminderTitle(context: Context, key: String, atMs: Long, zone: ZoneId): String? {
        val catalog = PlaySubscriptionStore(context).read()
        if (!catalog.reminders) return null
        val occurrence = try {
            LocalDate.parse(key.substringAfterLast(':'))
        } catch (_: DateTimeParseException) {
            return null
        }
        if (reminderTime(occurrence, catalog.reminderDays, zone).toEpochMilli() != atMs) return null
        val identity = key.substringBeforeLast(':', "")
        return catalog.forecastSubscriptions.firstOrNull {
            it.key == identity && it.renewalDates(occurrence, occurrence, zone).isNotEmpty()
        }?.title
    }

    private fun reminderTime(occurrence: LocalDate, days: Int, zone: ZoneId): Instant =
        occurrence.minusDays(days.toLong()).atTime(9, 0).atZone(zone).toInstant()

    fun restoreBackgroundWork(context: Context) = PlaySubscriptionWork.schedule(context, PlaySubscriptionStore(context).read())

    suspend fun runWorker(context: Context, attempt: Int): ListenableWorker.Result = runPlaySubscriptionWork(context, attempt)
}
