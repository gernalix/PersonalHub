package com.gernalix.personalhub

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.HubActivityEntity
import com.gernalix.personalhub.core.database.HubActivityPayloadKind
import com.gernalix.personalhub.core.database.HubActivityStatus
import com.gernalix.personalhub.core.database.HubActivityUndoEffect
import com.gernalix.personalhub.core.database.HubActivityUndoEngine
import com.gernalix.personalhub.core.database.HubActivityUndoResult
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.sostanze.hub.SubstancesHistoryUndo
import com.example.multitimetracker.hub.TimerHistoryUndo
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.ui.HubFeedback
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel

/** A foreground-only bridge from PH's existing committed activity register to the shared UI. */
internal object HubActivityFeedback {
    private const val PAGE_SIZE = 64
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scans = Channel<Unit>(Channel.CONFLATED)
    private val foreground = AtomicBoolean(false)
    private var lastRowId: Long = 0L
    private var lastSemanticRowId: Long = 0L

    fun install(app: Application) {
        var database = PersonalHubDatabase.get(app)
        // Never replay the user's previous history as transient messages on application startup.
        lastRowId = latestRowId(database)
        lastSemanticRowId = latestSemanticRowId(database)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { foreground.set(true); scans.trySend(Unit) }
            override fun onActivityPaused(activity: Activity) { foreground.set(false) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // mutation_events is an extension table, outside Room's invalidation table registry.
        // Use the existing writer gate so direct SQL/Timer writes are covered as well as DAOs.
        DatabaseGate.addMutationObserver { scans.trySend(Unit) }
        scope.launch {
            for (request in scans) {
                runCatching {
                    val active = PersonalHubDatabase.get(app)
                    if (database !== active) {
                        database = active
                        // A profile switch must not replay its history or undo another profile.
                        lastRowId = latestRowId(active)
                        lastSemanticRowId = latestSemanticRowId(active)
                    } else {
                        scanSemanticActions(app, active)
                        scanCommittedActions(app, active)
                    }
                }.onFailure { error ->
                    Log.w("PHUndoFeedback", "Unable to read committed activity feedback", error)
                }
            }
        }
    }

    internal fun semanticFeedbackForRange(
        database: PersonalHubDatabase,
        afterRowId: Long,
        highWatermark: Long,
    ): List<MutationEvent> {
        var position = afterRowId
        val transactions = linkedSetOf<String>()
        val timerCompletions = hashSetOf<String>()
        while (position < highWatermark) {
            val rows = database.openHelper.readableDatabase.query(
                """SELECT rowid, transaction_id, CASE WHEN event_type='timer.transition.completed' THEN event_id END
                   FROM mutation_events WHERE rowid > ? AND rowid <= ? ORDER BY rowid LIMIT ?""",
                arrayOf<Any>(position, highWatermark, PAGE_SIZE),
            ).use { cursor ->
                var count = 0
                while (cursor.moveToNext()) {
                    position = cursor.getLong(0)
                    transactions += cursor.getString(1)
                    if (!cursor.isNull(2)) timerCompletions += cursor.getString(2)
                    count++
                }
                count
            }
            if (rows < PAGE_SIZE) break
        }
        // byTransaction can see a completion committed after this scan took its
        // upper bound. Only its own scan may show the notice and offer Undo.
        return transactions.flatMap {
            semanticFeedbackEvents(MutationEventStore.byTransaction(database.openHelper.readableDatabase, it), timerCompletions)
        }
    }

    private suspend fun scanSemanticActions(app: Application, database: PersonalHubDatabase) {
        val highWatermark = latestSemanticRowId(database)
        if (highWatermark <= lastSemanticRowId || !foreground.get()) {
            lastSemanticRowId = highWatermark
            return
        }
        val events = semanticFeedbackForRange(database, lastSemanticRowId, highWatermark)
        lastSemanticRowId = highWatermark
        if (!foreground.get()) return
        semanticHistoryRows(events).forEach { row ->
            val target = resolveHistoryUndoTarget(
                database.openHelper.readableDatabase, row.transactionId,
            )
            // A resolved target is only an offer; the inverse checks current state again when
            // clicked. In particular, expensive history sandbox work never runs for every toast.
            val undo: (suspend () -> Boolean)? = target?.let {
                suspend {
                    if (PersonalHubDatabase.get(app) !== database) false
                    else when (val current = resolveHistoryUndoTarget(
                        database.openHelper.readableDatabase, row.transactionId,
                    )) {
                        is MutationUndoTarget.Timer -> TimerHistoryUndo.undo(app, database, current.transactionId)
                        is MutationUndoTarget.Intakes -> SubstancesHistoryUndo.undo(database, current.transactionId)
                        is MutationUndoTarget.Local -> LocalHistoryUndoEngine.undo(database, current.transactionId) is HubActivityUndoResult.Success
                        is MutationUndoTarget.Activity -> applyActivityUndo(database, current.activityId)
                        is MutationUndoTarget.Git -> withContext(Dispatchers.IO) {
                            if (!GitHistory.previewRevert(app, current.gitEventId).safe) false
                            else { GitHistory.revertEvent(app, current.gitEventId); true }
                        }
                        null -> false
                    }
                }
            }
            HubFeedback.post(row.text.title.take(180), undo)
        }
    }

    private suspend fun scanCommittedActions(app: Application, database: PersonalHubDatabase) {
        // An external DB restore may replace the register and restart its SQLite rowid sequence.
        val currentMax = latestRowId(database)
        if (currentMax < lastRowId) {
            lastRowId = currentMax
            return
        }
        while (true) {
            val ids = database.openHelper.readableDatabase.query(
                "SELECT rowid, id FROM hub_activity_log WHERE rowid > ? ORDER BY rowid LIMIT ?",
                arrayOf<Any>(lastRowId, PAGE_SIZE),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1))
                }
            }
            if (ids.isEmpty()) return
            lastRowId = ids.last().first
            if (foreground.get()) {
                val rows = ids.mapNotNull { (_, id) -> database.activityDao().byId(id) }
                groupActivityRows(rows).forEach { group ->
                    val action = group.firstOrNull(::isUserFeedbackCandidate) ?: return@forEach
                    // Prefer the semantic notice when both capture systems describe one action.
                    if (action.groupId?.let { groupId ->
                        MutationEventStore.byTransaction(database.openHelper.readableDatabase, groupId)
                            .any(::isSemanticFeedbackCandidate)
                    } == true) return@forEach
                    val undoId = safeUndoActivityId(group)?.takeIf {
                        action.payloadKind in setOf(
                            HubActivityPayloadKind.ROW_V1,
                            HubActivityPayloadKind.PEOPLE_EVENT_V1,
                        ) && (action.groupId?.let { groupId ->
                            database.activityDao().historyGroup(groupId).size == 1
                        } ?: true)
                    }
                    val message = humanizeActivity(action, action.entityLabel, action.moduleId)
                        .title.take(180)
                    HubFeedback.post(message, undoId?.let { id ->
                        suspend {
                            if (PersonalHubDatabase.get(app) !== database) false
                            else applyActivityUndo(database, id)
                        }
                    })
                }
            }
            if (ids.size < PAGE_SIZE) return
        }
    }

    private fun latestRowId(database: PersonalHubDatabase): Long =
        database.openHelper.readableDatabase.query(
            "SELECT COALESCE(MAX(rowid), 0) FROM hub_activity_log",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    private fun latestSemanticRowId(database: PersonalHubDatabase): Long =
        database.openHelper.readableDatabase.query(
            "SELECT COALESCE(MAX(rowid), 0) FROM mutation_events",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    private suspend fun applyActivityUndo(database: PersonalHubDatabase, id: String): Boolean =
        when (val result = HubActivityUndoEngine.undo(database, id)) {
            is HubActivityUndoResult.Success -> {
                result.entityRef?.let { ref ->
                    when (result.effect) {
                        HubActivityUndoEffect.DELETED -> HubContextRuntime.canonicalDeletedIfInitialized(ref)
                        HubActivityUndoEffect.LIFECYCLE_CHANGED -> HubContextRuntime.canonicalLifecycleChangedIfInitialized(ref)
                    }
                }
                true
            }
            is HubActivityUndoResult.Conflict -> false
        }
}

/** Reverts are already acknowledged by the clicked Snackbar; never recursively offer Undo. */
internal fun isSemanticFeedbackCandidate(event: MutationEvent): Boolean =
    event.actorType == "user" &&
        event.actorSource !in setOf("history_revert", "history_bulk_revert", "hub_undo")

/** Session intention is acknowledged once its postcommit continuation is known.
 * Pending/attempted receipts must not produce repeated partial toasts or Undo. */
internal fun semanticFeedbackEvents(
    group: List<MutationEvent>,
    timerCompletions: Set<String>? = null,
): List<MutationEvent> {
    val owners = group.filter { it.actorType == "user" && it.actorSource == "timer_session_transition" }
    if (owners.size > 1) return emptyList()
    val owner = owners.singleOrNull()
    if (owner != null && group.none { event ->
        event.eventType == "timer.transition.completed" && event.actorType == "system" &&
            (timerCompletions == null || event.eventId in timerCompletions) &&
            event.actorSource == "timer_session_transition_runtime" && event.transactionId == owner.transactionId && event.sequence > owner.sequence &&
            runCatching { org.json.JSONObject(event.contextJson).getString("owner_event_id") == owner.eventId &&
                org.json.JSONObject(requireNotNull(event.afterJson)).getString("state") == "completed" }.getOrDefault(false)
    }) return emptyList()
    return group.filter(::isSemanticFeedbackCandidate)
}

/** Exclude automated events, compensating undo records, and previously reverted entries. */
internal fun isUserFeedbackCandidate(activity: HubActivityEntity): Boolean =
    activity.origin == "user" &&
        !activity.isSystem &&
        activity.revertsActivityId == null &&
        activity.status == HubActivityStatus.ACTIVE
