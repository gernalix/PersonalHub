// v317
package com.example.multitimetracker.core.session

import android.content.Context
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.TimeFenceTimerScheduler
import com.example.multitimetracker.TimedSessionSupport
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.TimedTagNotificationType
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.SessionRepository
import com.example.multitimetracker.persistence.TemporalSessionQuery
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import kotlinx.coroutines.runBlocking

/**
 * Default implementation backed by [SessionRepository].
 *
 * NOTE: This class is intentionally thin. It exists to enforce architectural boundaries:
 * callers depend on [SessionCore], not on [SessionRepository] directly.
 */
@OptIn(com.example.multitimetracker.util.CapsuleWriteApi::class)
class DefaultSessionCore(private val context: Context) : SessionCore {

    // v317 PERF: avoid allocating a new repository instance for every call.
    private val repo: SessionRepository by lazy(LazyThreadSafetyMode.NONE) {
        SessionRepository(context)
    }
    private val temporalQuery: TemporalSessionQuery by lazy(LazyThreadSafetyMode.NONE) {
        TemporalSessionQuery(context)
    }

    override fun readSessionById(sessionId: Long): SessionUi? =
        repo.readSessionById(sessionId)

    override fun readAllSessions(): List<SessionUi> =
        repo.readAllSessions()

    override fun hasSessionHistory(): Boolean = repo.hasSessionHistory()

    override fun searchSessions(query: String, limit: Int): List<SessionUi> =
        repo.searchSessions(query, limit)

    override fun readTemporalSessions(fromMs: Long, toMs: Long, limit: Int, offset: Int): List<SessionUi> =
        repo.readTemporalSessions(fromMs, toMs, limit, offset)

    fun readTemporalSessionsKeyset(fromMs: Long, toMs: Long, limit: Int, cursorStartMs: Long?, cursorId: Long?): List<SessionUi> =
        temporalQuery.read(fromMs, toMs, limit, cursorStartMs, cursorId)

    override fun readRunningSessions(): List<SessionUi> =
        repo.readRunningSessions()

    override fun insertSession(title: String, startMs: Long, endMs: Long?, tagIds: Set<Long>, expectedEndMsOverride: Long?): Long {
        val sessionId = repo.insertSession(
            title = title,
            startMs = startMs,
            endMs = endMs,
            tagIds = tagIds,
            expectedEndMsOverride = expectedEndMsOverride,
        )
        syncTimedSessionAlarm(sessionId)
        return sessionId
    }

    override fun updateSessionMeta(sessionId: Long, title: String, tagIds: Set<Long>, userEdit: Boolean) {
        repo.updateSessionMeta(sessionId = sessionId, title = title, tagIds = tagIds, historySource = if (userEdit) "timer_session_edit" else null)
        syncTimedSessionAlarm(sessionId)
    }

    override fun updateSessionTimes(sessionId: Long, startMs: Long, endMs: Long?, userEdit: Boolean) {
        repo.updateSessionTimes(sessionId = sessionId, startMs = startMs, endMs = endMs, historySource = if (userEdit) "timer_session_edit" else null)
        syncTimedSessionAlarm(sessionId)
    }

    override fun softDeleteSession(sessionId: Long, userEdit: Boolean) {
        if (!repo.softDeleteSession(sessionId = sessionId, historySource = if (userEdit) "timer_session_delete" else null)) return
        TimeFenceTimerScheduler.cancelTimedSession(context, sessionId)
        runBlocking {
            val ref = HubEntityRef("timer", "session", sessionId.toString())
            // Preserve the binding identity and links for an explicit reversible deletion.
            if (userEdit) HubContextRuntime.canonicalLifecycleChangedIfInitialized(ref)
            else HubContextRuntime.canonicalDeletedIfInitialized(ref)
        }
    }

    override fun ensureRunningSessionRow(title: String, startMs: Long, tagIds: Set<Long>, nowMs: Long): Long {
        val sessionId = repo.ensureRunningSessionRow(title = title, startMs = startMs, tagIds = tagIds, nowMs = nowMs)
        syncTimedSessionAlarm(sessionId)
        return sessionId
    }

    override fun computeUnionTotalsClosedForTagIds(tagIds: Set<Long>): Map<Long, Long> =
        repo.computeUnionTotalsClosedForTagIds(tagIds = tagIds)

    internal fun syncTimedSessionAlarm(sessionId: Long) {
        val session = repo.readSessionById(sessionId)
        if (session == null) {
            TimeFenceTimerScheduler.cancelTimedSession(context, sessionId)
            return
        }
        val tags = SnapshotStore.load(context)?.tags.orEmpty()
        val nowMs = System.currentTimeMillis()
        val timedMatch = TimedSessionSupport.findTimedTagMatchForSession(session, tags)
        val expectedEndMs = session.expectedEndMs
        val isRandomTimer = RandomTimerStore.isRandomSession(context, session.id)
        val shouldSchedule = session.endMs == null &&
            expectedEndMs != null &&
            expectedEndMs > nowMs &&
            ((timedMatch != null && timedMatch.notificationType != TimedTagNotificationType.NONE) || isRandomTimer)

        if (shouldSchedule) {
            TimeFenceTimerScheduler.scheduleTimedSession(
                context = context,
                sessionId = session.id,
                fireAtMs = expectedEndMs,
                alarmStyle = !isRandomTimer && timedMatch?.notificationType == TimedTagNotificationType.ALARM,
            )
        } else {
            TimeFenceTimerScheduler.cancelTimedSession(context, session.id)
        }
    }
}
