package com.gernalix.personalhub.core.alerts

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles

/** An adapter supplies the existing Android identity and precision for a profile-owned slot. */
data class HubAlertSlot(
    val profile: String,
    val atMs: Long,
    val intent: Intent,
    val precision: HubAlarmPrecision,
    val requestCode: Int = 0,
    val oneShot: Boolean = false,
) {
    val identity: String get() = requireNotNull(intent.dataString)
}

data class HubAlertOccurrence(val key: String, val atMs: Long)

/** Owns placement, cancellation and recovery bookkeeping for profile-scoped reminders. */
object HubAlertEngine {
    fun cancel(context: Context, slot: HubAlertSlot) {
        operation(context, slot, PendingIntent.FLAG_NO_CREATE)?.let { HubAlarmPlatform.cancel(context, it) }
    }

    fun reconcileSlots(
        context: Context,
        profile: String,
        nowMs: Long,
        previous: Collection<HubAlertSlot>,
        desired: Collection<HubAlertSlot>,
    ): Boolean = DatabaseGate.access {
        if (profile != DatabaseProfiles.activeProfileId(context)) return@access false
        val next = desired.associateBy(HubAlertSlot::identity)
        require(next.values.all { it.profile == profile })
        for (slot in previous) {
            // Due inexact alarms may still be queued. The Worker checks the authoritative row.
            if (slot.profile == profile && slot.identity !in next && slot.atMs > nowMs) cancel(context, slot)
        }
        placeAll(context, next.values)
    }

    /** Uses an existing private journal. Its identities must round-trip through [decode]. */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun reconcileTracked(
        context: Context,
        profile: String,
        nowMs: Long,
        journal: String,
        key: String,
        desired: Collection<HubAlertSlot>,
        decode: (String) -> HubAlertSlot?,
        retireLegacy: () -> Unit = {},
    ): Boolean = DatabaseGate.access {
        if (profile != DatabaseProfiles.activeProfileId(context)) return@access false
        val prefs = context.getSharedPreferences(journal, Context.MODE_PRIVATE)
        val previous = prefs.getStringSet(key, emptySet()).orEmpty().toSet()
        val next = desired.associateBy(HubAlertSlot::identity)
        require(next.values.all { it.profile == profile })
        val recoverable = previous + next.keys
        // Journal before arming an OS alarm. On process death, a later pass can still cancel it.
        if (recoverable != previous && !prefs.edit().putStringSet(key, recoverable).commit()) return@access false
        retireLegacy()
        val retained = (previous - next.keys).filterTo(mutableSetOf()) { identity ->
            val slot = decode(identity) ?: return@filterTo false
            when {
                slot.profile != profile -> true
                slot.atMs <= nowMs -> operation(context, slot, PendingIntent.FLAG_NO_CREATE) != null
                else -> {
                    cancel(context, slot)
                    false
                }
            }
        }
        val scheduled = placeAll(context, next.values)
        val final = retained + next.keys
        val recorded = final == recoverable || prefs.edit().putStringSet(key, final).commit()
        scheduled && recorded
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    fun retireTracked(
        context: Context,
        profile: String,
        journal: String,
        key: String,
        decode: (String) -> HubAlertSlot?,
    ): Boolean = DatabaseGate.access {
        val prefs = context.getSharedPreferences(journal, Context.MODE_PRIVATE)
        val previous = prefs.getStringSet(key, emptySet()).orEmpty().toSet()
        val retained = previous.filterTo(mutableSetOf()) { identity ->
            val slot = decode(identity) ?: return@filterTo false
            if (slot.profile != profile) return@filterTo true
            cancel(context, slot)
            false
        }
        retained == previous || prefs.edit().putStringSet(key, retained).commit()
    }

    /** Reconciles a single wake-up for a source with expiring candidates and durable receipts. */
    fun reconcileNext(
        context: Context,
        slot: HubAlertSlot,
        nowMs: Long,
        candidates: Collection<HubAlertOccurrence>,
        delivered: Set<String>,
        dispatch: Boolean,
        post: (String) -> Boolean,
        record: (Set<String>) -> Unit,
    ): Boolean = DatabaseGate.access {
        if (slot.profile != DatabaseProfiles.activeProfileId(context)) return@access false
        if (!HubNotificationPlatform.canPost(context)) {
            cancel(context, slot)
            return@access true
        }

        val outstanding = candidates.sortedBy(HubAlertOccurrence::atMs)
            .distinctBy(HubAlertOccurrence::key).filterNot { it.key in delivered }
        val posted = if (dispatch) {
            outstanding.takeWhile { it.atMs <= nowMs }.mapNotNullTo(mutableSetOf()) {
                it.key.takeIf(post)
            }
        } else emptySet()
        if (posted.isNotEmpty()) record(posted)
        val next = outstanding.filterNot { it.key in posted }.minOfOrNull {
            if (it.atMs > nowMs) it.atMs else nowMs + if (dispatch) 300_000 else 1_000
        }
        if (next == null) {
            cancel(context, slot)
            true
        } else {
            placeAll(context, listOf(slot.copy(atMs = next)))
        }
    }

    private fun placeAll(context: Context, slots: Collection<HubAlertSlot>): Boolean {
        var allPlaced = true
        for (slot in slots) {
            val pending = operation(context, slot, PendingIntent.FLAG_UPDATE_CURRENT)
            val placed = pending != null && HubAlarmPlatform.schedule(context, slot.atMs, pending, slot.precision)
            allPlaced = allPlaced && placed
        }
        return allPlaced
    }

    private fun operation(context: Context, slot: HubAlertSlot, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            context, slot.requestCode, slot.intent,
            HubNotificationPlatform.pendingIntentFlags(flags or if (slot.oneShot) PendingIntent.FLAG_ONE_SHOT else 0),
        )
}
