package com.example.multitimetracker.persistence

import android.content.Context
import com.example.multitimetracker.TimedSessionSupport
import androidx.room.withTransaction
import com.example.multitimetracker.capsules.alerts.public.PlannedTimeFenceEffect
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONObject

/** Postcommit continuation of one session command, using only the existing semantic
 * register. Never replays an attempted operation: a process death/exception after
 * dispatch has an unknown outcome, not evidence that nothing happened.
 *
 * Reconciliation must await actual reminder reconciliation, not merely queue a job.
 * Delivery true means accepted dispatch, never acknowledgement by downstream Tasker.
 * Interactive add/toggle commands call this after the persistence owner returns. */
internal object SessionTransitionRuntime {
    const val SOURCE = "timer_session_transition_runtime"

    suspend fun complete(
        context: Context,
        transition: CommittedSessionTransition,
        reconcile: suspend () -> Unit,
        deliver: suspend (PlannedTimeFenceEffect) -> Boolean,
        deliverNativeCompletion: suspend (PlannedTimedSessionCompletion) -> Unit = {
            TimedSessionSupport.showCompletionNotificationIfNeeded(context, it.session, it.tags, transition.transactionId)
        },
    ): Boolean {
        val database = transition.version.database
        suspend fun record(type: String, before: String, after: String, index: Int? = null,
                           claim: Boolean = false): Boolean {
            requireCurrentProfile(context, database)
            return database.withTransaction {
                if (PersonalHubDatabase.get(context) !== database) throw StaleSnapshotWrite()
                val db = database.openHelper.writableDatabase
                if (SnapshotFieldRevisions.read(db, "*") != transition.version.revision) throw StaleSnapshotWrite()
                val events = MutationEventStore.byTransaction(db, transition.transactionId)
                val owner = events.single { it.actorSource == SessionTransitions.SOURCE && it.actorType == "user" }
                check(owner.entityId == transition.sessionId.toString())
                val plan = JSONObject(owner.contextJson).getJSONArray("planned_effects")
                check(plan.length() == transition.effects.size)
                transition.effects.forEachIndexed { i, effect ->
                    check(plan.getJSONObject(i).toString() == SessionTransitions.effectJson(effect).toString())
                }
                val ownerContext = JSONObject(owner.contextJson)
                val ownerVersion = ownerContext.getInt("owner_version")
                check(ownerVersion in 1..7)
                val baseVersion = if (ownerVersion == 6) ownerContext.getInt("random_base_version") else if (ownerVersion == 7) 3 else ownerVersion
                if (ownerVersion == 7) check(ownerContext.getString("command") == "start_chain" && ownerContext.getLong("chain_start_id") > 0 && ownerContext.getBoolean("start_event_requested"))
                if (ownerVersion == 6) {
                    check(baseVersion in setOf(1, 2, 4) && ownerContext.has("native_completion"))
                    check(owner.eventType == when (baseVersion) { 1 -> "timer.session.stopped"; 2 -> "timer.session.edited"; else -> "timer.session.deleted" })
                    check(ownerContext.getString("command") == when (baseVersion) { 1 -> "stop"; 2 -> "edit_metadata"; else -> "delete" })
                    check(com.example.multitimetracker.RandomTimerStore.isRandomSession(db, transition.sessionId))
                    val journal = com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore.byTransaction(db, transition.transactionId)
                    com.example.multitimetracker.RandomTimerStore.requireNamespaceAnchor(db, ownerContext.getJSONObject("random_namespace_anchor"), journal.first().sequence)
                    check(journal.none { it.table == "hub_preferences" })
                }
                val expiryKey = if (baseVersion == 3 || baseVersion == 5) "start_expiry" else "metadata_expiry"
                if (baseVersion in 2..3 || baseVersion == 5) check(ownerContext.has("native_completion") && ownerContext.has(expiryKey) &&
                    owner.eventType == if (baseVersion == 3 || baseVersion == 5) "timer.session.started" else "timer.session.edited")
                if (baseVersion == 4) check(owner.eventType == "timer.session.deleted" &&
                    ownerContext.getString("deletion_policy") == "soft_delete_without_stop_or_advance" &&
                    ownerContext.has("native_completion") && ownerContext.isNull("native_completion") && plan.length() == 0)
                if (ownerVersion == 5) {
                    check(ownerContext.getString("command") == "start_random" && plan.length() == 0 && !ownerContext.getBoolean("start_event_requested"))
                    com.example.multitimetracker.RandomTimerStore.requireNamespaceHistory(db,
                        com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore.byTransaction(db, transition.transactionId),
                        ownerContext.getJSONObject("random_runs_before"), ownerContext.getJSONObject("random_runs_after"))
                }
                val native = transition.nativeCompletion
                if (baseVersion == 1) check(native == null)
                if (native == null) check(ownerContext.isNull("native_completion"))
                else check(ownerContext.getJSONObject("native_completion").toString() == SessionTransitions.nativeCompletionJson(native).toString())
                if ((baseVersion in 2..3 || baseVersion == 5) && !ownerContext.isNull(expiryKey)) {
                    val expiry = ownerContext.getJSONObject(expiryKey)
                    check((expiry.getString("notification_type") == "NONE") == (native == null))
                    if (native != null) check(native.session.expectedEndMs == expiry.getLong("deadline_ms"))
                }
                val prior = events.filter { it.actorSource == SOURCE }
                if (claim && prior.isNotEmpty()) return@withTransaction false
                val details = JSONObject().put("owner_event_id", owner.eventId)
                if (index != null) details.put("effect_index", index)
                if (type == "timer.transition.completed") {
                    check(prior.count { it.eventType == "timer.runtime.completed" } == 1)
                    check(prior.count { it.eventType in setOf("timer.effect.dispatched", "timer.effect.declined") } == plan.length())
                    check(prior.count { it.eventType in setOf("timer.native.attempted", "timer.native.requested") } == if (native == null) 0 else 2)
                    // A declined prompt consumed a rule reservation. The domain inverse
                    // must restore that state; an unconfirmed native request is not none.
                    details.put("external_effects", if (native != null) "unconfirmed" else if (plan.length() == 0) "none" else
                        if (prior.any { it.eventType == "timer.effect.dispatched" }) "dispatched" else "declined")
                }
                MutationEventStore.append(db, MutationEventDraft(
                    transactionId = transition.transactionId, module = "timer", eventType = type,
                    entityType = "session", entityId = transition.sessionId.toString(),
                    actorType = "system", actorSource = SOURCE,
                    beforeJson = JSONObject().put("state", before).toString(),
                    afterJson = JSONObject().put("state", after).toString(), contextJson = details.toString(),
                ))
                true
            }
        }

        // This durable claim prevents both a concurrent second continuation and replay
        // after cancellation. No SQL transaction/lock spans an Android callback.
        if (!record("timer.runtime.attempted", "pending", "attempted", claim = true)) return false
        requireCurrentProfile(context, database)
        reconcile()
        record("timer.runtime.completed", "attempted", "completed")
        transition.effects.forEachIndexed { index, effect ->
            record("timer.effect.attempted", "pending", "attempted", index)
            requireCurrentProfile(context, database)
            val accepted = deliver(effect)
            record(if (accepted) "timer.effect.dispatched" else "timer.effect.declined", "attempted",
                if (accepted) "dispatched" else "declined", index)
        }
        transition.nativeCompletion?.let { completion ->
            record("timer.native.attempted", "pending", "attempted")
            requireCurrentProfile(context, database)
            deliverNativeCompletion(completion)
            // The existing notification API has no acknowledgement result. A returned
            // request is recorded as such, never as proved delivery or "no effects".
            record("timer.native.requested", "attempted", "requested")
        }
        record("timer.transition.completed", "pending", "completed")
        return true
    }

    private fun requireCurrentProfile(context: Context, database: PersonalHubDatabase) {
        if (PersonalHubDatabase.get(context) !== database) throw StaleSnapshotWrite()
    }
}
