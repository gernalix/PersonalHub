package com.example.multitimetracker.persistence

import android.content.Context
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.requireTimedSessionExpectation
import com.example.multitimetracker.TimedSessionSupport
import com.example.multitimetracker.RandomTimerStore
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryChange
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevision
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class CommittedSessionUndo(val transactionId: String, val sessionId: Long,
    val affectedSessionIds: Set<Long>, val version: SnapshotWriteVersion)

/** Domain inverse: newly created sessions become tombstones, never physical deletions.
 * This preserves canonical identity and prevents stale snapshot bootstrap resurrection.
 * Runtime reconciliation is separate; this receipt alone never proves Android completion. */
internal object SessionTransitionUndo {
    private val rowColumns = setOf("id", "title", "start_ms", "end_ms", "expected_end_ms", "created_at_ms", "updated_at_ms", "deleted_at_ms", "canonical_id")
    private val changedFields = setOf("activeChainRun", "timeFenceRules")
    private data class Plan(val owner: MutationEvent, val before: Map<Long, JSONObject>, val after: Map<Long, JSONObject>,
        val fieldsBefore: JSONObject, val fieldsAfter: JSONObject, val journal: List<LocalHistoryChange>)

    fun available(db: SupportSQLiteDatabase, transaction: String): Boolean = safe { plan(db, transaction, deep = false) != null } ?: false

    suspend fun commit(context: Context, database: PersonalHubDatabase, transaction: String): CommittedSessionUndo? {
        if (PersonalHubDatabase.get(context) !== database) return null
        check(!database.openHelper.writableDatabase.inTransaction()) { "Session Undo must own its commit boundary" }
        val result = database.withTransaction {
            if (PersonalHubDatabase.get(context) !== database) return@withTransaction null
            val db = database.openHelper.writableDatabase
            val plan = safe { plan(db, transaction, deep = true) } ?: return@withTransaction null
            val compensation = "undo:" + UUID.randomUUID()
            val previous = db.query("SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use { c ->
                if (!c.moveToFirst()) null else (0..3).map { if (c.isNull(it)) null else c.getString(it) }
            }
            val previousUndo = db.query("SELECT original_activity_id FROM hub_activity_undo_context WHERE id=1").use { if (it.moveToFirst()) it.getString(0) else null }
            GitDataTracking.setEditContext(db, "user", "hub_undo", groupId = compensation)
            db.execSQL("INSERT OR REPLACE INTO hub_activity_undo_context(id,original_activity_id) VALUES(1,?)", arrayOf("transaction:$transaction"))
            try {
                val now = System.currentTimeMillis()
                for ((id, after) in plan.after) {
                    val before = plan.before[id]
                    if (before == null) {
                        db.execSQL("UPDATE sessions SET deleted_at_ms=?,updated_at_ms=? WHERE id=?", arrayOf(now, now, id))
                    } else if (JSONObject(plan.owner.contextJson).getString("command") == "edit_metadata") {
                        db.execSQL("UPDATE sessions SET title=?,end_ms=?,expected_end_ms=?,updated_at_ms=? WHERE id=?",
                            arrayOf(value(before, "title"), value(before, "end_ms"), value(before, "expected_end_ms"), before.getLong("updated_at_ms"), id))
                        for (tag in tagIds(after) - tagIds(before)) db.execSQL("DELETE FROM session_tags WHERE session_id=? AND tag_id=?", arrayOf(id, tag))
                        for (tag in tagIds(before) - tagIds(after)) db.execSQL("INSERT INTO session_tags(session_id,tag_id) VALUES(?,?)", arrayOf(id, tag))
                    } else {
                        db.execSQL("UPDATE sessions SET end_ms=?,expected_end_ms=?,deleted_at_ms=?,updated_at_ms=? WHERE id=?",
                            arrayOf(value(before, "end_ms"), value(before, "expected_end_ms"), value(before, "deleted_at_ms"), before.getLong("updated_at_ms"), id))
                    }
                    // Keep binding identity, including unlinked bindings, for historical references.
                    if (JSONObject(plan.owner.contextJson).getString("command") != "edit_metadata")
                        HubContextRuntime.canonicalLifecycleChangedIfInitialized(HubEntityRef("timer", "session", id.toString()))
                }
                val ownerContext = JSONObject(plan.owner.contextJson)
                if (ownerContext.getInt("owner_version") == 5) {
                    RandomTimerStore.writeNamespaceImage(db, ownerContext.getJSONObject("random_runs_before"))
                }
                if (plan.fieldsBefore.length() > 0) {
                    val root = root(db)
                    plan.fieldsBefore.keys().forEach { field ->
                        val image = plan.fieldsBefore.getJSONObject(field)
                        if (image.getBoolean("present")) root.put(field, image.get("value")) else root.remove(field)
                    }
                    db.execSQL("UPDATE snapshot SET json=?,saved_at_ms=? WHERE id=1", arrayOf<Any>(root.toString(), now))
                }
                val expectedRows = plan.after.toSortedMap().map { (id, after) ->
                    plan.before[id] ?: JSONObject(after.toString()).put("deleted_at_ms", now).put("updated_at_ms", now)
                }
                check(SessionTransitions.rows(db, plan.after.keys).toString() == JSONArray(expectedRows).toString()) { "Session Undo did not restore its rows" }
                val restored = root(db)
                plan.fieldsBefore.keys().forEach { field ->
                    val image = plan.fieldsBefore.getJSONObject(field)
                    check(image.getBoolean("present") == restored.has(field) && image.get("value").toString() == (restored.opt(field) ?: JSONObject.NULL).toString())
                }
                if (JSONObject(plan.owner.contextJson).getString("command") != "edit_metadata") plan.after.forEach { (id, row) ->
                    db.query("SELECT lifecycle FROM hub_entity_bindings WHERE module_id='timer' AND entity_kind='session' AND canonical_id=?",
                        arrayOf(row.getString("canonical_id"))).use { c ->
                        if (c.moveToFirst()) check(c.getString(0) == if (id in plan.before) "ACTIVE" else "DELETED")
                    }
                }
                SnapshotFieldRevisions.advanceGraphRevision(db)
                db.execSQL("UPDATE hub_local_changes SET reverted_by=? WHERE transaction_id=? AND reverted_by IS NULL", arrayOf(compensation, transaction))
                db.execSQL("UPDATE hub_activity_log SET status='REVERTED',reverted_at=? WHERE group_id=? AND status='ACTIVE'", arrayOf<Any>(now, transaction))
                MutationEventStore.append(db, MutationEventDraft(transactionId = compensation, module = "timer",
                    eventType = "timer.session.restored", entityType = "session", entityId = plan.owner.entityId,
                    actorSource = "hub_undo", beforeJson = plan.owner.afterJson ?: JSONObject().put("session", plan.after.values.single()).toString(), afterJson = plan.owner.beforeJson,
                    contextJson = JSONObject().put("name", JSONObject(plan.owner.contextJson).optString("name"))
                        .put("reverts_transaction", transaction).put("runtime_state", "pending")
                        .put("undone_command", JSONObject(plan.owner.contextJson).getString("command"))
                        .put("affected_session_ids", JSONArray(plan.after.keys.sorted())).toString()))
                CommittedSessionUndo(compensation, requireNotNull(plan.owner.entityId).toLong(), plan.after.keys,
                    SnapshotWriteFence.receipt(database, db))
            } finally {
                db.execSQL("DELETE FROM hub_activity_undo_context WHERE id=1")
                if (previousUndo != null) db.execSQL("INSERT INTO hub_activity_undo_context(id,original_activity_id) VALUES(1,?)", arrayOf(previousUndo))
                if (previous == null) GitDataTracking.clearEditContext(db)
                else GitDataTracking.setEditContext(db, previous[0]!!, previous[1]!!, previous[2], previous[3])
            }
        }
        if (result != null) PersistentMutationTracker.record(context, "SessionTransitionUndo.commit")
        return result
    }

    /** Reconcile current native reminders after the inverse committed. Never emits
     * ON_START/ON_STOP or Tasker events and never claims to retract a delivered alert. */
    suspend fun completeRuntime(context: Context, undo: CommittedSessionUndo): Boolean {
        val database = undo.version.database
        suspend fun record(completed: Boolean): Boolean {
            if (PersonalHubDatabase.get(context) !== database) throw StaleSnapshotWrite()
            return database.withTransaction {
                if (PersonalHubDatabase.get(context) !== database) throw StaleSnapshotWrite()
                val db = database.openHelper.writableDatabase
                if (SnapshotFieldRevisions.read(db, "*") != undo.version.revision) throw StaleSnapshotWrite()
                val events = MutationEventStore.byTransaction(db, undo.transactionId)
                val owner = events.single { it.eventType == "timer.session.restored" && it.actorSource == "hub_undo" }
                check(owner.entityId == undo.sessionId.toString())
                val ids = JSONObject(owner.contextJson).getJSONArray("affected_session_ids")
                check((0 until ids.length()).map { ids.getLong(it) }.toSet() == undo.affectedSessionIds)
                val previous = events.filter { it.actorSource == SessionTransitionRuntime.SOURCE }
                if (!completed && previous.isNotEmpty()) return@withTransaction false
                if (completed) check(previous.map { it.eventType } == listOf("timer.runtime.attempted"))
                MutationEventStore.append(db, MutationEventDraft(transactionId = undo.transactionId,
                    module = "timer", eventType = if (completed) "timer.undo.completed" else "timer.runtime.attempted",
                    entityType = "session", entityId = owner.entityId, actorType = "system", actorSource = SessionTransitionRuntime.SOURCE,
                    beforeJson = JSONObject().put("state", if (completed) "attempted" else "pending").toString(),
                    afterJson = JSONObject().put("state", if (completed) "completed" else "attempted").toString(),
                    contextJson = JSONObject().put("owner_event_id", owner.eventId).put("external_effects", "none").toString()))
                true
            }
        }
        return try {
            if (!record(completed = false)) return false
            withContext(Dispatchers.IO) {
                if (PersonalHubDatabase.get(context) !== database) throw StaleSnapshotWrite()
                val tags = SnapshotStore.readHistoryTags(database.openHelper.readableDatabase)
                val sessions = SessionRepository(context).readRunningSessions()
                TimedSessionSupport.syncScheduledAlarms(context, sessions, tags, mutableSetOf(),
                    System.currentTimeMillis(), affectedSessionIds = undo.affectedSessionIds)
            }
            record(completed = true)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            android.util.Log.w("TimerHistoryUndo", "Session inverse reminder reconciliation could not complete", error)
            false
        }
    }

    private fun plan(db: SupportSQLiteDatabase, transaction: String, deep: Boolean): Plan? {
        val events = MutationEventStore.byTransaction(db, transaction)
        val owner = events.singleOrNull { it.actorType == "user" && it.actorSource == SessionTransitions.SOURCE } ?: return null
        require(owner.eventType in setOf("timer.session.started", "timer.session.stopped", "timer.session.edited", "timer.session.deleted") && owner.module == "timer" && owner.entityType == "session" && owner.schemaVersion == 1)
        val id = requireNotNull(owner.entityId).toLong().also { require(it > 0) }
        require(events.all { it.module == "timer" && (it == owner || it.actorType == "system" && it.actorSource in setOf(SessionTransitions.SOURCE, SessionTransitionRuntime.SOURCE)) })
        val context = JSONObject(owner.contextJson)
        val metadata = owner.eventType == "timer.session.edited"
        val deletion = owner.eventType == "timer.session.deleted"
        val version = context.getInt("owner_version")
        val chainStart = version == 7
        val randomCreation = version == 5
        val randomOperation = version == 6
        val baseVersion = if (randomOperation) context.getInt("random_base_version") else if (chainStart) 3 else version
        if (randomOperation) require(baseVersion in setOf(1, 2, 4) && context.has("native_completion") && context.isNull("native_completion"))
        require(if (randomCreation) owner.eventType == "timer.session.started" else if (deletion) baseVersion == 4 else if (metadata) baseVersion == 2 else if (owner.eventType.endsWith("started")) !randomOperation && (baseVersion == 1 || baseVersion == 3) else baseVersion == 1)
        if (version == 3 || chainStart || randomCreation) require(context.has("native_completion") && context.isNull("native_completion") && context.has("start_expiry"))
        require(context.getString("command") == if (randomCreation) "start_random" else if (chainStart) "start_chain" else if (deletion) "delete" else if (metadata) "edit_metadata" else if (owner.eventType.endsWith("started")) "start" else "stop")
        if (deletion) require(context.has("native_completion") && context.isNull("native_completion") &&
            context.getString("deletion_policy") == "soft_delete_without_stop_or_advance" &&
            !context.getBoolean("start_event_requested") && !context.getBoolean("ignored_short") && context.getJSONArray("planned_effects").length() == 0)
        if (metadata) require(context.has("native_completion") && context.isNull("native_completion") && context.has("metadata_expiry"))
        if (metadata && randomOperation) require(context.isNull("metadata_expiry"))
        verifyRuntime(owner, events.filter { it.actorSource == SessionTransitionRuntime.SOURCE }, context.getJSONArray("planned_effects").length())
        val before = rows(context.getJSONArray("session_rows_before"))
        val after = rows(context.getJSONArray("session_rows_after"))
        require(after.containsKey(id) && after.size in 1..2 && after.keys.containsAll(before.keys))
        // Random operations require their own namespace causality proof; legacy
        // ordinary owners must not offer an inverse for a Random session.
        if (randomCreation) verifyRandomCreation(db, transaction, context, after.values.single())
        else if (randomOperation) {
            require(before.keys == setOf(id) && RandomTimerStore.isRandomSession(db, id))
            require(value(before.getValue(id), "expected_end_ms") == RandomTimerStore.expectedEndMs(db, id, before.getValue(id).getLong("start_ms")))
        } else require(after.keys.none { RandomTimerStore.isRandomSession(db, it) })
        if (owner.eventType.endsWith("started")) require(before.isEmpty() && after.size == 1)
        else require(before.keys == setOf(id) && (!(metadata || deletion) || after.keys == before.keys))
        before.values.forEach { require(it.isNull("end_ms") && it.isNull("deleted_at_ms")) }
        (before.values + after.values.filter { it.isNull("end_ms") && it.isNull("deleted_at_ms") }).forEach { row ->
            val deadline = value(row, "expected_end_ms") as? Long
            require(deadline == null || deadline > System.currentTimeMillis())
        }
        val fieldsBefore = context.getJSONObject("snapshot_fields_before")
        val fieldsAfter = context.getJSONObject("snapshot_fields_after")
        val fields = fieldsBefore.keys().asSequence().toSet()
        require(fields == fieldsAfter.keys().asSequence().toSet() && changedFields.containsAll(fields))
        for (field in fields + "activeChainRun" + (if ("activeChainRun" in fields) setOf("chains") else emptySet())) {
            val expected = revision(context.getJSONObject("field_versions_after").getJSONObject(field))
            require(SnapshotFieldRevisions.read(db, field) == expected)
            val previous = revision(context.getJSONObject("field_versions_before").getJSONObject(field))
            val changed = field in fields && fieldsBefore.getJSONObject(field).toString() != fieldsAfter.getJSONObject(field).toString()
            require(previous.epoch == expected.epoch && expected.revision - previous.revision == if (changed) 1L else 0L)
        }
        val journal = LocalHistoryStore.byTransaction(db, transaction)
        require(journal.isNotEmpty() && journal.all { it.revertedBy == null && it.actor == "system" && it.source == SessionTransitions.SOURCE })
        if (randomOperation) {
            require(journal.none { it.table == "hub_preferences" })
            RandomTimerStore.requireNamespaceAnchor(db, context.getJSONObject("random_namespace_anchor"), journal.first().sequence)
        }
        val recorded = context.getJSONArray("journal_sequences")
        require(recorded.length() == journal.size && journal.map { it.sequence } == (0 until recorded.length()).map { recorded.getLong(it) })
        val last = journal.last().sequence
        for (sessionId in after.keys) {
            require(!db.query("SELECT 1 FROM hub_local_changes WHERE sequence>? AND ((table_name='sessions' AND (before_key=? OR after_key=?)) OR (table_name='session_tags' AND (before_key LIKE ? OR after_key LIKE ?))) LIMIT 1",
                arrayOf<Any>(last, "i$sessionId", "i$sessionId", "i$sessionId:%", "i$sessionId:%")).use { it.moveToFirst() })
        }
        if (chainStart) verifyChainStart(db, context, root(db), after)
        if (deep) {
            require(SessionTransitions.rows(db, after.keys).toString() == JSONArray(after.toSortedMap().values.toList()).toString())
            val current = root(db)
            verifySnapshot(context, current, before, after)
            fields.forEach { field ->
                val image = fieldsAfter.getJSONObject(field)
                require(image.getBoolean("present") == current.has(field) && image.get("value").toString() == (current.opt(field) ?: JSONObject.NULL).toString())
                require(fieldsBefore.getJSONObject(field).keys().asSequence().toSet() == setOf("present", "value"))
            }
            val tags = SnapshotStore.readHistoryTags(db)
            before.values.forEach { row ->
                require(tagIds(row).all { tagId -> tags.any { it.id == tagId && !it.isDeleted } })
                val tagDeadline = requireTimedSessionExpectation(tagIds(row), tags, row.getLong("start_ms"))
                val expected = if (randomOperation) RandomTimerStore.expectedEndMs(db, row.getLong("id"), row.getLong("start_ms")) ?: tagDeadline else tagDeadline
                require(value(row, "expected_end_ms") == expected && (expected == null || expected > System.currentTimeMillis()))
            }
            after.values.forEach { row ->
                require(tagIds(row).all { tagId -> tags.any { it.id == tagId && !it.isDeleted } })
                // Once its native deadline passed, an alarm may already have fired.
                // Absence of an ON_START/ON_STOP effect does not prove otherwise.
                val deadline = value(row, "expected_end_ms") as? Long
                if (row.isNull("end_ms") && row.isNull("deleted_at_ms")) {
                    require(deadline == if (randomCreation || randomOperation) RandomTimerStore.expectedEndMs(db, row.getLong("id"), row.getLong("start_ms")) ?: requireTimedSessionExpectation(tagIds(row), tags, row.getLong("start_ms")) else requireTimedSessionExpectation(tagIds(row), tags, row.getLong("start_ms")))
                    require(deadline == null || deadline > System.currentTimeMillis())
                }
            }
            verifyJournal(db, journal, before, after, context.optBoolean("ignored_short"), metadata, deletion, randomCreation)
        }
        return Plan(owner, before, after, fieldsBefore, fieldsAfter, journal)
    }

    private fun verifyChainStart(db: SupportSQLiteDatabase, context: JSONObject, current: JSONObject, after: Map<Long, JSONObject>) {
        require(context.getString("command") == "start_chain" && context.getBoolean("start_event_requested") && !context.getBoolean("ignored_short"))
        val beforeField = context.getJSONObject("snapshot_fields_before").getJSONObject("activeChainRun")
        val afterField = context.getJSONObject("snapshot_fields_after").getJSONObject("activeChainRun")
        require(afterField.getBoolean("present"))
        val run = afterField.getJSONObject("value")
        fun valid(value: JSONObject) = value.keys().asSequence().toSet() == setOf("chainId", "stepIndex", "currentSessionId") &&
            value.keys().asSequence().all { value.get(it) is Int || value.get(it) is Long } &&
            value.getLong("chainId") > 0 && value.getLong("currentSessionId") > 0 && value.getInt("stepIndex") >= 0
        fun chain(value: JSONObject): JSONObject {
            require(valid(value))
            val definitions = current.getJSONArray("chains")
            val definition = (0 until definitions.length()).map(definitions::getJSONObject).single { it.getLong("id") == value.getLong("chainId") }
            require(!definition.optBoolean("isDeleted") && value.getInt("stepIndex") < definition.getJSONArray("steps").length())
            return definition
        }
        val definition = chain(run)
        require(run.getLong("chainId") == context.getLong("chain_start_id") && run.getInt("stepIndex") == 0 && after.keys == setOf(run.getLong("currentSessionId")))
        val step = definition.getJSONArray("steps").getJSONObject(0)
        val stepTags = (step.optJSONArray("tagIds") ?: JSONArray()).let { array -> (0 until array.length()).map { array.getLong(it) }.toSet() }
        val title = step.optString("name").trim().ifBlank {
            SnapshotStore.readHistoryTags(db).filter { it.id in stepTags && !it.isDeleted }.map { it.name }
                .takeIf { it.isNotEmpty() }?.joinToString(" + ") ?: "Step 1"
        }
        val created = after.values.single()
        require(created.getString("title") == title && tagIds(created) == stepTags)
        val previousRows = context.getJSONArray("previous_chain_session")
        if (beforeField.getBoolean("present") && !beforeField.isNull("value")) {
            val previousRun = beforeField.getJSONObject("value")
            chain(previousRun)
            val previousId = previousRun.getLong("currentSessionId")
            require(previousRows.length() == 1 && previousRows.getJSONObject(0).getLong("id") == previousId && previousId !in after)
            require(previousRows.getJSONObject(0).isNull("end_ms") && previousRows.getJSONObject(0).isNull("deleted_at_ms"))
            val previousDeadline = value(previousRows.getJSONObject(0), "expected_end_ms") as? Long
            require(previousDeadline == null || previousDeadline > System.currentTimeMillis())
            require(SessionTransitions.rows(db, setOf(previousId)).toString() == previousRows.toString() &&
                SessionTransitions.sessionJournalSequence(db, previousId) == context.getLong("previous_chain_sequence"))
        } else require(previousRows.length() == 0 && context.isNull("previous_chain_sequence"))
    }

    private fun verifyRandomCreation(db: SupportSQLiteDatabase, transaction: String, context: JSONObject, row: JSONObject) {
        require(context.isNull("start_expiry") && !context.getBoolean("start_event_requested") &&
            !context.getBoolean("ignored_short") && context.getJSONArray("planned_effects").length() == 0 &&
            context.getJSONObject("snapshot_fields_before").length() == 0)
        require(row.getString("title").isEmpty() && row.isNull("end_ms") && row.isNull("deleted_at_ms") && tagIds(row).isEmpty())
        val before = context.getJSONObject("random_runs_before")
        val after = context.getJSONObject("random_runs_after")
        require(before.keys().asSequence().toSet() == setOf("present", "value") && after.keys().asSequence().toSet() == setOf("present", "value"))
        require(after.getBoolean("present"))
        val id = row.getLong("id").toString()
        val expected = if (before.getBoolean("present")) JSONObject(before.getJSONObject("value").toString()) else {
            require(before.isNull("value")); JSONObject()
        }
        val ids = (if (expected.has("ids")) expected.getJSONArray("ids") else JSONArray()).let { array ->
            (0 until array.length()).map { array.getString(it) }.toSet()
        }
        require(id !in ids && !expected.has("target_$id") && !expected.has("answered_$id"))
        val target = after.getJSONObject("value").get("target_$id")
        require(target is Int && target > 0)
        expected.put("ids", JSONArray((ids + id).sorted())).put("target_$id", target).put("answered_$id", false)
        require(expected.toString() == after.getJSONObject("value").toString())
        require(row.getLong("expected_end_ms") == Math.addExact(row.getLong("start_ms"), target.toLong() * 60_000L))
        RandomTimerStore.requireNamespaceHistory(db, LocalHistoryStore.byTransaction(db, transaction), before, after)
    }

    private fun verifySnapshot(context: JSONObject, current: JSONObject, before: Map<Long, JSONObject>, after: Map<Long, JSONObject>) {
        val fieldsBefore = context.getJSONObject("snapshot_fields_before")
        val fieldsAfter = context.getJSONObject("snapshot_fields_after")
        val added = after.keys - before.keys
        val metadata = context.getString("command") == "edit_metadata"
        val deletion = context.getString("command") == "delete"
        if (deletion) {
            val removed = after.values.single()
            require(added.isEmpty() && removed.isNull("end_ms") && !removed.isNull("deleted_at_ms") && !fieldsBefore.has("timeFenceRules"))
        } else if (metadata) {
            require(added.isEmpty() && !fieldsBefore.has("activeChainRun") && !context.getBoolean("ignored_short"))
            val previous = before.values.single()
            val edited = after.values.single()
            require(edited.isNull("deleted_at_ms"))
            if (context.isNull("metadata_expiry")) require(edited.isNull("end_ms"))
            else {
                val expiry = context.getJSONObject("metadata_expiry")
                require(expiry.getString("notification_type") == "NONE" && expiry.getLong("deadline_ms") > 0 &&
                    expiry.getLong("deadline_ms") == edited.getLong("end_ms") && expiry.getLong("deadline_ms") == edited.getLong("expected_end_ms") &&
                    expiry.getLong("deadline_ms") <= context.getLong("requested_at_ms"))
            }
            val firstNaming = previous.getString("title").isBlank() && tagIds(previous).isEmpty() &&
                (edited.getString("title").trim().isNotBlank() || tagIds(edited).isNotEmpty())
            require(context.getBoolean("start_event_requested") == firstNaming)
        } else if (before.isNotEmpty()) {
            val stopped = after.getValue(before.keys.single())
            if (context.getBoolean("ignored_short")) require(stopped.isNull("end_ms") && !stopped.isNull("deleted_at_ms"))
            else require(!stopped.isNull("end_ms") && stopped.isNull("deleted_at_ms"))
            if (!fieldsBefore.has("activeChainRun")) require(added.isEmpty())
        } else require(context.getInt("owner_version") == 7 || !fieldsBefore.has("activeChainRun"))
        added.forEach { id ->
            val row = after.getValue(id)
            require(row.isNull("deleted_at_ms"))
            if (context.getInt("owner_version") in setOf(3, 7) && !context.isNull("start_expiry")) {
                val expiry = context.getJSONObject("start_expiry")
                require(context.getString("command") in setOf("start", "start_chain") && expiry.getString("notification_type") == "NONE" &&
                    expiry.getLong("deadline_ms") > 0 && expiry.getLong("deadline_ms") == row.getLong("end_ms") &&
                    expiry.getLong("deadline_ms") == row.getLong("expected_end_ms") &&
                    expiry.getLong("deadline_ms") <= context.getLong("requested_at_ms"))
            } else require(row.isNull("end_ms"))
        }
        if (fieldsBefore.has("activeChainRun") && context.getInt("owner_version") != 7) {
            val original = fieldsBefore.getJSONObject("activeChainRun")
            val next = fieldsAfter.getJSONObject("activeChainRun")
            require(original.getBoolean("present"))
            val run = original.getJSONObject("value")
            fun valid(run: JSONObject) = run.keys().asSequence().toSet() == setOf("chainId", "stepIndex", "currentSessionId") &&
                run.keys().asSequence().all { run.get(it) is Int || run.get(it) is Long } &&
                run.getLong("chainId") > 0 && run.getInt("stepIndex") >= 0 && run.getLong("currentSessionId") > 0
            require(valid(run) && run.getLong("currentSessionId") == before.keys.single())
            val chains = current.getJSONArray("chains")
            val chain = (0 until chains.length()).map(chains::getJSONObject).single { it.getLong("id") == run.getLong("chainId") }
            require(!chain.optBoolean("isDeleted") && run.getInt("stepIndex") < chain.getJSONArray("steps").length())
            if (next.getBoolean("present")) {
                val following = next.getJSONObject("value")
                require(valid(following) && following.getLong("chainId") == run.getLong("chainId") &&
                    following.getInt("stepIndex") == run.getInt("stepIndex") + 1 &&
                    added == setOf(following.getLong("currentSessionId")) && following.getInt("stepIndex") < chain.getJSONArray("steps").length())
            } else require(next.isNull("value") && added.isEmpty() && (deletion || run.getInt("stepIndex") == chain.getJSONArray("steps").length() - 1))
        }
        val planned = context.getJSONArray("planned_effects")
        require(fieldsBefore.has("timeFenceRules") == (planned.length() > 0))
        if (planned.length() > 0) {
            val original = fieldsBefore.getJSONObject("timeFenceRules")
            val next = fieldsAfter.getJSONObject("timeFenceRules")
            require(original.getBoolean("present") && next.getBoolean("present"))
            val oldRules = original.getJSONArray("value")
            val newRules = next.getJSONArray("value")
            require(oldRules.length() == newRules.length())
            val plannedIds = (0 until planned.length()).map { planned.getJSONObject(it).getLong("rule_id") }.toSet()
            val seen = mutableSetOf<Long>()
            repeat(oldRules.length()) { index ->
                val old = oldRules.getJSONObject(index)
                val new = newRules.getJSONObject(index)
                val id = old.getLong("id")
                val stateKeys = setOf("isEnabled", "lastFiredAtMs")
                val keys = old.keys().asSequence().toSet() + new.keys().asSequence().toSet()
                require(seen.add(id) && id == new.getLong("id") &&
                    old.keys().asSequence().toSet() - stateKeys == new.keys().asSequence().toSet() - stateKeys)
                keys.forEach { key -> if (key !in stateKeys || id !in plannedIds) require((old.opt(key) ?: JSONObject.NULL).toString() == (new.opt(key) ?: JSONObject.NULL).toString()) }
                if (id in plannedIds) {
                    require(old.getBoolean("isEnabled") && new.getLong("lastFiredAtMs") == context.getLong("requested_at_ms"))
                    require(new.getBoolean("isEnabled") == (old.getString("scope") != "ONE_TIME"))
                }
            }
            require(seen.containsAll(plannedIds))
        }
    }

    private fun verifyRuntime(owner: MutationEvent, facts: List<MutationEvent>, count: Int) {
        require(facts.size == 3 + count * 2)
        val types = mutableListOf("timer.runtime.attempted", "timer.runtime.completed")
        repeat(count) { types += listOf("timer.effect.attempted", "timer.effect.declined") }
        types += "timer.transition.completed"
        require(facts.map { it.eventType } == types && facts.first().sequence > owner.sequence)
        facts.forEachIndexed { i, event ->
            require(event.entityId == owner.entityId && event.entityType == "session" && event.schemaVersion == 1)
            val context = JSONObject(event.contextJson)
            require(context.getString("owner_event_id") == owner.eventId)
            val effect = i in 2 until facts.lastIndex
            if (effect) require(context.getInt("effect_index") == (i - 2) / 2)
            val previous = if (event.eventType.endsWith("attempted") || i == facts.lastIndex) "pending" else "attempted"
            val next = if (event.eventType.endsWith("attempted")) "attempted" else if (event.eventType.endsWith("declined")) "declined" else "completed"
            require(JSONObject(requireNotNull(event.beforeJson)).getString("state") == previous && JSONObject(requireNotNull(event.afterJson)).getString("state") == next)
        }
        require(JSONObject(facts.last().contextJson).getString("external_effects") == if (count == 0) "none" else "declined")
    }

    private fun verifyJournal(db: SupportSQLiteDatabase, journal: List<LocalHistoryChange>, before: Map<Long, JSONObject>, after: Map<Long, JSONObject>, ignored: Boolean, metadata: Boolean, deletion: Boolean, randomCreation: Boolean) {
        val images = before.mapValues { (_, row) -> rowColumns.associateWith { value(row, it) }.toMutableMap() }.toMutableMap()
        val tags = before.mapValues { (_, row) -> tagIds(row).toMutableSet() }.toMutableMap()
        for (change in journal) {
            val old = LocalHistoryStore.payload(db, change, true)
            val new = LocalHistoryStore.payload(db, change, false)
            when (change.table) {
                "sessions" -> {
                    val id = (LocalHistoryStore.decodeValues(requireNotNull(change.afterKey)).single() as Long)
                    require(id in after && change.operation in setOf("INSERT", "UPDATE"))
                    if (change.operation == "INSERT") {
                        require(id !in images && change.beforeKey == null && old == null && new?.keys == rowColumns)
                        images[id] = requireNotNull(new).toMutableMap(); tags[id] = mutableSetOf()
                    } else {
                        if (deletion) require(change.columns.all { it in setOf("deleted_at_ms", "updated_at_ms") })
                        if (metadata) require(change.columns.all { it in (setOf("title", "expected_end_ms", "updated_at_ms") +
                            (if (after.getValue(id).isNull("end_ms")) emptySet() else setOf("end_ms"))) })
                        require(change.beforeKey == change.afterKey && old != null && new != null && old.keys == change.columns.toSet() && new.keys == old.keys)
                        val current = requireNotNull(images[id])
                        require(old.all { (key, value) -> current[key] == value })
                        current.putAll(new)
                    }
                }
                "session_tags" -> {
                    require(change.operation == "INSERT" || metadata && change.operation == "DELETE")
                    val payload = if (change.operation == "INSERT") new else old
                    require(payload?.keys == setOf("session_id", "tag_id"))
                    val id = payload?.get("session_id") as Long
                    val tag = payload["tag_id"] as Long
                    require(id in after && (metadata || id !in before))
                    if (change.operation == "INSERT") require(old == null && requireNotNull(tags[id]).add(tag))
                    else require(new == null && requireNotNull(tags[id]).remove(tag))
                }
                "hub_preferences" -> require(randomCreation) // Full payload, key and causality checked by requireNamespaceHistory.
                "hub_entity_bindings" -> {
                    require((ignored || deletion) && change.operation == "UPDATE" && change.beforeKey == change.afterKey && change.columns.all { it in setOf("lifecycle", "updated_at") })
                    require(old?.get("lifecycle") == "ACTIVE" && new?.get("lifecycle") == "DELETED")
                    val bindingId = LocalHistoryStore.decodeValues(requireNotNull(change.afterKey)).single() as String
                    db.query("SELECT canonical_id,lifecycle,updated_at FROM hub_entity_bindings WHERE id=? AND module_id='timer' AND entity_kind='session'", arrayOf(bindingId)).use { c ->
                        require(c.moveToFirst() && before.values.single().getString("canonical_id") == c.getString(0) && c.getString(1) == "DELETED")
                        require(new["updated_at"] == c.getLong(2))
                    }
                    require(!db.query("SELECT 1 FROM hub_local_changes WHERE table_name='hub_entity_bindings' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
                        arrayOf<Any?>(journal.last().sequence, change.afterKey, change.afterKey)).use { it.moveToFirst() })
                }
                else -> error("Unexpected session transition journal table: ${change.table}")
            }
        }
        require(images.keys == after.keys)
        after.forEach { (id, row) ->
            require(images[id] == rowColumns.associateWith { value(row, it) } && tags[id] == tagIds(row))
        }
        before.forEach { (id, row) ->
            val editable = if (deletion) setOf("deleted_at_ms", "updated_at_ms") else if (metadata) {
                setOf("title", "expected_end_ms", "updated_at_ms") + (if (after.getValue(id).isNull("end_ms")) emptySet() else setOf("end_ms"))
            } else setOf("end_ms", "expected_end_ms", "deleted_at_ms", "updated_at_ms")
            require((rowColumns - editable).all { value(row, it) == value(after.getValue(id), it) })
            if (!metadata) require(tagIds(row) == tagIds(after.getValue(id)))
        }
    }

    private fun rows(array: JSONArray): Map<Long, JSONObject> = linkedMapOf<Long, JSONObject>().also { rows ->
        repeat(array.length()) { i ->
            val row = array.getJSONObject(i)
            require(row.keys().asSequence().toSet() == rowColumns + "tag_ids")
            val id = row.getLong("id").also { require(it > 0) }
            require(rows.put(id, row) == null && row.getLong("start_ms") > 0 && row.getString("canonical_id").isNotBlank())
            require(row.isNull("end_ms") || row.getLong("end_ms") >= row.getLong("start_ms"))
            tagIds(row)
        }
    }
    private fun tagIds(row: JSONObject): Set<Long> = row.getJSONArray("tag_ids").let { ids ->
        (0 until ids.length()).map { ids.getLong(it).also { id -> require(id > 0) } }.also { require(it.distinct().size == it.size) }.toSet()
    }
    private fun value(row: JSONObject, key: String): Any? = row.get(key).takeUnless { it == JSONObject.NULL }?.let { if (it is Int) it.toLong() else it }
    private fun root(db: SupportSQLiteDatabase) = db.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); JSONObject(it.getString(0)) }
    private fun revision(json: JSONObject) = SnapshotFieldRevision(json.getString("epoch"), json.getLong("revision"))
    private inline fun <T> safe(block: () -> T): T? = try { block() }
        catch (error: CancellationException) { throw error }
        catch (_: IllegalArgumentException) { null }
        catch (_: IllegalStateException) { null }
        catch (_: ClassCastException) { null }
        catch (_: NoSuchElementException) { null }
        catch (_: java.nio.charset.CharacterCodingException) { null }
        catch (_: org.json.JSONException) { null }
}
