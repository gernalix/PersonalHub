package com.example.multitimetracker

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.persistence.SessionRepository
import com.example.multitimetracker.persistence.SnapshotStore
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONObject
import com.example.multitimetracker.capsules.alerts.core.buildTimedSessionRestorePlan
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TimedTagNotificationType

private const val MINUTE_MS = 60_000L

data class TimedTagMatch(
    val tag: Tag,
    val durationMinutes: Int,
    val expectedEndMs: Long,
    val notificationType: TimedTagNotificationType,
)

fun Tag.isTimedTag(): Boolean = (timedDurationMinutes ?: 0) > 0

fun findSingleTimedTagMatch(
    tagIds: Set<Long>,
    tags: List<Tag>,
    startMs: Long,
): TimedTagMatch? {
    val timedTags = tags.filter { it.id in tagIds && !it.isDeleted && (it.timedDurationMinutes ?: 0) > 0 }
    if (timedTags.size != 1) return null
    val tag = timedTags.first()
    val durationMinutes = tag.timedDurationMinutes ?: return null
    return TimedTagMatch(
        tag = tag,
        durationMinutes = durationMinutes,
        expectedEndMs = startMs + (durationMinutes.toLong() * MINUTE_MS),
        notificationType = tag.notificationType,
    )
}

fun requireTimedSessionExpectation(
    tagIds: Set<Long>,
    tags: List<Tag>,
    startMs: Long,
): Long? {
    val timedTags = tags.filter { it.id in tagIds && !it.isDeleted && (it.timedDurationMinutes ?: 0) > 0 }
    require(timedTags.size <= 1) { "Only one timed tag is allowed per session." }
    val tag = timedTags.firstOrNull() ?: return null
    val durationMinutes = tag.timedDurationMinutes ?: return null
    return startMs + (durationMinutes.toLong() * MINUTE_MS)
}

fun formatTimedDurationMinutes(totalMinutes: Int?): String {
    val minutes = (totalMinutes ?: 0).coerceAtLeast(0)
    if (minutes <= 0) return ""
    val hoursPart = minutes / 60
    val minutesPart = minutes % 60
    return buildString {
        if (hoursPart > 0) append("${hoursPart}h")
        if (minutesPart > 0) {
            if (isNotEmpty()) append(" ")
            append("${minutesPart}m")
        }
        if (isEmpty()) append("0m")
    }
}

fun timedTagDisplayLabel(tag: Tag): String {
    val suffix = if (tag.isTimedTag()) " ⏱${formatTimedDurationMinutes(tag.timedDurationMinutes)}" else ""
    val base = tag.name.trim().ifBlank { tag.id.toString() }
    return "$base$suffix"
}

object TimedSessionSupport {
    fun findTimedTagMatchForSession(session: SessionUi, tags: List<Tag>): TimedTagMatch? =
        findSingleTimedTagMatch(session.tagIds, tags, session.startMs)

    private const val EXPIRY_SOURCE = "timer_expiry_runtime"
    private const val EXPIRY_PENDING = "timer.expiry.pending"

    internal fun reconcileExpiredSessions(
        context: Context, tags: List<Tag>, nowMs: Long, notify: Boolean,
        profileId: String = DatabaseProfiles.activeProfileId(context),
        sessionId: Long? = null, expectedDatabase: PersonalHubDatabase? = null,
        afterSelection: () -> Unit = {}, beforeDispatch: () -> Unit = {}, beforeRequest: () -> Unit = {},
    ): Boolean {
        val repository = SessionRepository(context)
        val database = DatabaseGate.accessIfOpen {
            if (DatabaseProfiles.activeProfileId(context) != profileId) null
            else PersonalHubDatabase.get(context).takeIf { expectedDatabase == null || it === expectedDatabase }
        } ?: return false
        fun <T> inProfile(block: (SupportSQLiteDatabase) -> T): T? = DatabaseGate.accessIfOpen {
            if (DatabaseProfiles.activeProfileId(context) != profileId || PersonalHubDatabase.get(context) !== database) {
                null
            } else block(database.openHelper.writableDatabase)
        }

        val expired = inProfile { db ->
            repository.readRunningSessions().filter { session ->
                (sessionId == null || session.id == sessionId) && session.expectedEndMs?.let { it <= nowMs } == true
            }.map { it to sessionRevision(db, it.id) }
        } ?: return false
        afterSelection()
        val closed = inProfile { db ->
            val changed = mutableListOf<Long>()
            db.beginTransaction()
            try {
                val currentTags = if (notify && expired.isNotEmpty()) SnapshotStore.readHistoryTags(db).ifEmpty { tags } else tags
                for ((candidate, revision) in expired) {
                    val session = repository.readSessionById(candidate.id) ?: continue
                    if (candidate != session || revision != sessionRevision(db, session.id)) continue
                    val deadline = requireNotNull(session.expectedEndMs)
                    repository.expireInTransaction(session, deadline)
                    changed += session.id
                    val notice = if (notify) completionNotice(context, session, currentTags) else null
                    if (notice != null) {
                        val contextJson = notice.toJson().put("profile", profileId)
                            .put("deadline", deadline).put("revision", sessionRevision(db, session.id))
                        expiryEvent(db, MutationEventStore.newTransactionId(), session.id, "pending", "running", contextJson)
                    }
                }
                if (changed.isNotEmpty()) SnapshotFieldRevisions.advanceGraphRevision(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            changed.forEach { TimeFenceTimerScheduler.cancelTimedSession(context, it) }
            changed.isNotEmpty()
        } ?: return false
        if (!notify) return closed

        val pending = inProfile { db ->
            db.query("""
                SELECT p.transaction_id, p.entity_id, p.context_json FROM mutation_events p
                WHERE p.event_type=? AND p.actor_source=?
                  AND NOT EXISTS (SELECT 1 FROM mutation_events r WHERE r.transaction_id=p.transaction_id
                    AND r.actor_source=p.actor_source AND r.event_type<>p.event_type)
                """.trimIndent(), arrayOf(EXPIRY_PENDING, EXPIRY_SOURCE)).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val id = rows.getString(1)?.toLongOrNull() ?: continue
                        if (sessionId == null || sessionId == id) {
                            add(Triple(rows.getString(0), id, JSONObject(rows.getString(2))))
                        }
                    }
                }
            }
        }.orEmpty()
        for ((transactionId, id, plan) in pending) {
            if (plan.optString("profile") != profileId) continue
            val notice = CompletionNotice(plan.getString("title"), plan.getString("message"),
                TimedTagNotificationType.valueOf(plan.getString("type")), random = plan.getBoolean("random"))
            if (!TimeFenceNotifier.canRequestTimedNotification(context, notice.type)) continue
            beforeDispatch()
            val claim = inProfile { db ->
                if (MutationEventStore.byTransaction(db, transactionId).any {
                        it.actorSource == EXPIRY_SOURCE && it.eventType != EXPIRY_PENDING
                    }) return@inProfile false
                val row = repository.readSessionById(id)
                val valid = row?.endMs == plan.getLong("deadline") &&
                    sessionRevision(db, id) == plan.getLong("revision") &&
                    (!plan.getBoolean("random") ||
                        RandomTimerStore.unansweredCompletedSession(context, listOfNotNull(row)) != null)
                expiryEvent(db, transactionId, id, if (valid) "attempted" else "discarded", "pending")
                valid
            } == true
            if (claim) {
                beforeRequest()
                notice.request(context, id, plan.getLong("deadline"), profileId, transactionId)
                inProfile { db -> expiryEvent(db, transactionId, id, "requested", "attempted") }
            }
        }
        return closed
    }

    private fun sessionRevision(db: SupportSQLiteDatabase, id: Long): Long =
        db.query("""
            SELECT COALESCE(MAX(sequence), 0) FROM ${LocalHistoryStore.TABLE}
            WHERE (table_name='sessions' AND (before_key=? OR after_key=?))
               OR (table_name='session_tags' AND (before_key GLOB ? OR after_key GLOB ?))
            """.trimIndent(), arrayOf("i$id", "i$id", "i$id:*", "i$id:*")).use {
            check(it.moveToFirst())
            it.getLong(0)
        }

    private fun expiryEvent(
        db: SupportSQLiteDatabase, transactionId: String, id: Long, state: String, before: String,
        context: JSONObject = JSONObject(),
    ) {
        MutationEventStore.append(db, MutationEventDraft(
            transactionId = transactionId, module = "timer", eventType = "timer.expiry.$state",
            entityType = "session", entityId = id.toString(), actorType = "system", actorSource = EXPIRY_SOURCE,
            beforeJson = JSONObject().put("state", before).toString(),
            afterJson = JSONObject().put("state", state).toString(), contextJson = context.toString(),
        ))
    }

    fun syncScheduledAlarms(
        context: Context,
        runningSessions: List<SessionUi>,
        tags: List<Tag>,
        trackedSessionIds: MutableSet<Long>,
        nowMs: Long,
        affectedSessionIds: Set<Long> = emptySet(),
    ) = synchronized(trackedSessionIds) {
        val randomSessionIds = RandomTimerStore.randomSessionIds(context)
        val plan = buildTimedSessionRestorePlan(
            sessions = runningSessions,
            tags = tags,
            nowMs = nowMs,
            randomSessionIds = randomSessionIds,
        )
        val desiredIds = plan.alarms.mapTo(mutableSetOf()) { it.sessionId }
        plan.alarms.forEach { alarm ->
            TimeFenceTimerScheduler.scheduleTimedSession(
                context = context,
                sessionId = alarm.sessionId,
                fireAtMs = alarm.fireAtMs,
                alarmStyle = alarm.alarmStyle,
            )
        }
        // A closed historical row cannot acquire an alarm. Reconcile only current
        // candidates, alarms we tracked, and rows changed by this command or Undo.
        val candidates = runningSessions.mapTo(mutableSetOf()) { it.id }
        candidates.addAll(trackedSessionIds)
        candidates.addAll(affectedSessionIds)
        candidates.removeAll(desiredIds)
        candidates.forEach { TimeFenceTimerScheduler.cancelTimedSession(context, it) }

        trackedSessionIds.clear()
        trackedSessionIds.addAll(desiredIds)
        Unit
    }

    internal fun showCompletionNotificationIfNeeded(
        context: Context, session: SessionUi, tags: List<Tag>, transactionId: String,
    ) {
        val profileId = DatabaseProfiles.activeProfileId(context)
        completionNotice(context, session, tags)
            ?.request(context, session.id, session.expectedEndMs, profileId, transactionId)
    }

    private fun completionNotice(context: Context, session: SessionUi, tags: List<Tag>): CompletionNotice? {
        if (RandomTimerStore.isRandomSession(context, session.id)) {
            return CompletionNotice(context.getString(R.string.random_timer_notification_title),
                context.getString(R.string.random_timer_prompt_title), TimedTagNotificationType.NORMAL, random = true)
        }
        val timedMatch = findTimedTagMatchForSession(session, tags) ?: return null
        if (timedMatch.notificationType == TimedTagNotificationType.NONE) return null
        return CompletionNotice(session.title.trim().ifBlank { timedTagDisplayLabel(timedMatch.tag) },
            "Reached scheduled end time.", timedMatch.notificationType)
    }

    private data class CompletionNotice(
        val title: String, val message: String, val type: TimedTagNotificationType, val random: Boolean = false,
    ) {
        fun toJson() = JSONObject().put("title", title).put("message", message).put("type", type.name).put("random", random)

        fun request(context: Context, id: Long, deadline: Long?, profileId: String, transactionId: String) {
            TimeFenceNotifier.notifyTimedSession(context, id.toInt(), title, message, type,
                occurrenceId = "session:$transactionId", profileId = profileId,
                question = if (random && deadline != null) RandomTimerQuestion(id, deadline) else null,
                historyMetadata = com.gernalix.personalhub.core.alerts.NotificationHistoryMetadata(
                    module = "timer", scheduledAt = deadline,
                    entityKind = "timer/session-local", entityId = id.toString()))
        }
    }
}
