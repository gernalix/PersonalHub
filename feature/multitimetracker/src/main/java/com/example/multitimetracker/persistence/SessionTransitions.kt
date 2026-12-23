package com.example.multitimetracker.persistence

import android.content.Context
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.capsules.alerts.public.PlannedTimeFenceEffect
import com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent
import com.example.multitimetracker.capsules.alerts.public.TimeFenceTransitionPolicy
import com.example.multitimetracker.capsules.chains.public.ChainAdvancePlan
import com.example.multitimetracker.capsules.chains.public.ChainTransitionPolicy
import com.example.multitimetracker.capsules.chains.public.ChainsSnapshot
import com.example.multitimetracker.model.*
import com.example.multitimetracker.shouldEmitStartForRunningSessionMetaUpdate
import com.example.multitimetracker.requireTimedSessionExpectation
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface SessionTransitionCommand {
    data class Start(val title: String, val startMs: Long, val tagIds: Set<Long>, val emitStart: Boolean = true, val issuedAtMs: Long = System.currentTimeMillis(), val chainId: Long? = null) : SessionTransitionCommand
    data class StartRandom(val startMs: Long, val targetMinutes: Int, val issuedAtMs: Long = System.currentTimeMillis()) : SessionTransitionCommand
    data class Stop(val sessionId: Long, val endMs: Long) : SessionTransitionCommand
    data class DeleteRunning(val sessionId: Long, val deletedAtMs: Long) : SessionTransitionCommand
    data class EditRunningMeta(val sessionId: Long, val title: String, val tagIds: Set<Long>, val editedAtMs: Long) : SessionTransitionCommand
}

internal data class PlannedTimedSessionCompletion(val session: SessionUi, val tags: List<Tag>)

internal data class CommittedSessionTransition(
    val transactionId: String,
    val sessionId: Long,
    val affectedSessionIds: Set<Long>,
    val effects: List<PlannedTimeFenceEffect>,
    val version: SnapshotWriteVersion,
    val ignoredShort: Boolean,
    val nativeCompletion: PlannedTimedSessionCompletion? = null,
)

/** Persistence owner only. No DefaultSessionCore, AlarmManager, prompts or Tasker
 * before commit. Runtime completion/Undo authorization are separate, not inferred
 * from this pending outcome. Interactive add/toggle commands use the separate
 * SessionTransitionRuntime continuation after this commit returns. */
@OptIn(CapsuleWriteApi::class)
internal object SessionTransitions {
    const val SOURCE = "timer_session_transition"
    private val fields = listOf("activeChainRun", "timeFenceRules", "chains", "tags")

    internal fun sessionJournalSequence(db: SupportSQLiteDatabase, id: Long): Long = db.query(
        "SELECT COALESCE(MAX(sequence),0) FROM hub_local_changes WHERE (table_name='sessions' AND (before_key=? OR after_key=?)) OR (table_name='session_tags' AND (before_key LIKE ? OR after_key LIKE ?))",
        arrayOf("i$id", "i$id", "i$id:%", "i$id:%")).use { it.moveToFirst(); it.getLong(0) }

    suspend fun commit(context: Context, source: LoadedSnapshotForUpdate,
                       command: SessionTransitionCommand): CommittedSessionTransition? {
        val database = PersonalHubDatabase.get(context)
        if (database !== source.version.database) throw StaleSnapshotWrite()
        check(!database.openHelper.writableDatabase.inTransaction()) { "Session transition must own its commit boundary" }
        val snapshot = source.snapshot ?: throw StaleSnapshotWrite()
        val requested = command
        val result = database.withTransaction {
            val command = if (requested is SessionTransitionCommand.Start && requested.chainId != null) {
                require(requested.chainId > 0)
                val chain = snapshot.chains.singleOrNull { it.id == requested.chainId && !it.isDeleted }
                    ?: return@withTransaction null
                val first = chain.steps.firstOrNull() ?: return@withTransaction null
                requested.copy(title = ChainTransitionPolicy.stepTitle(first, snapshot.tags, "Step 1"), tagIds = first.tagIds.toSet(), emitStart = true)
            } else requested
            val chainStartId = (command as? SessionTransitionCommand.Start)?.chainId
            val db = database.openHelper.writableDatabase
            if (PersonalHubDatabase.get(context) !== database || SnapshotFieldRevisions.read(db, "*") != source.version.revision)
                throw StaleSnapshotWrite()
            val repository = SessionRepository(context)
            val before = when (command) {
                is SessionTransitionCommand.Start -> null
                is SessionTransitionCommand.StartRandom -> null
                is SessionTransitionCommand.Stop -> repository.readSessionById(command.sessionId)
                is SessionTransitionCommand.DeleteRunning -> repository.readSessionById(command.sessionId)
                is SessionTransitionCommand.EditRunningMeta -> repository.readSessionById(command.sessionId)
            }
            if (command !is SessionTransitionCommand.Start && command !is SessionTransitionCommand.StartRandom && (before == null || before.endMs != null)) return@withTransaction null
            if (command is SessionTransitionCommand.DeleteRunning) require(command.deletedAtMs > 0) { "Invalid deletion time" }
            val metadataNeedsWrite = if (command is SessionTransitionCommand.EditRunningMeta) {
                val session = requireNotNull(before)
                require(command.editedAtMs > 0) { "Invalid session edit time" }
                validateTags(command.tagIds, snapshot.tags)
                val tagDeadline = requireTimedSessionExpectation(command.tagIds, snapshot.tags, session.startMs)
                val expected = RandomTimerStore.expectedEndMs(db, session.id, session.startMs) ?: tagDeadline
                val changed = session.title != command.title || session.tagIds != command.tagIds || session.expectedEndMs != expected
                if (!changed && (expected == null || expected > command.editedAtMs)) return@withTransaction null
                changed
            } else false
            val chainPlan = if (command is SessionTransitionCommand.Stop) {
                require(command.endMs >= requireNotNull(before).startMs) { "Session end precedes its start" }
                snapshot.activeChainRun?.takeIf { it.currentSessionId == command.sessionId }?.let { run ->
                    val chain = snapshot.chains.singleOrNull { it.id == run.chainId && !it.isDeleted }
                    require(chain != null && run.stepIndex in chain.steps.indices) { "Invalid active chain" }
                }
                ChainTransitionPolicy.onSessionStop(ChainsSnapshot(snapshot.chains, snapshot.activeChainRun), command.sessionId, snapshot.tags)
            } else ChainAdvancePlan.Unchanged
            if (command is SessionTransitionCommand.Start) {
                require(command.startMs > 0 && command.issuedAtMs > 0) { "Invalid session start or command time" }
                validateTags(command.tagIds, snapshot.tags)
            }
            if (command is SessionTransitionCommand.StartRandom) {
                require(command.startMs > 0 && command.issuedAtMs > 0 && command.targetMinutes > 0)
                Math.addExact(command.startMs, command.targetMinutes.toLong() * 60_000L)
                if (repository.readRunningSessions().any { RandomTimerStore.isRandomSession(db, it.id) }) return@withTransaction null
            }
            if (chainPlan is ChainAdvancePlan.NextStep) validateTags(chainPlan.tagIds, snapshot.tags)

            val transaction = MutationEventStore.newTransactionId()
            val root = root(db)
            val beforeFields = fieldImages(root, listOf("activeChainRun", "timeFenceRules"))
            val beforeVersions = versions(db, track = true)
            val beforeRows = rows(db, before?.let { setOf(it.id) }.orEmpty())
            val randomBefore = if (command is SessionTransitionCommand.StartRandom) RandomTimerStore.namespaceImage(db) else null
            val randomAnchor = before?.takeIf { RandomTimerStore.isRandomSession(db, it.id) }?.let { RandomTimerStore.namespaceAnchor(db) }
            val previousChainId = if (chainStartId != null) snapshot.activeChainRun?.currentSessionId else null
            val previousChainRows = rows(db, previousChainId?.let(::setOf).orEmpty())
            val previousChainSequence = previousChainId?.let { sessionJournalSequence(db, it) }
            val previousContext = editContext(db)
            GitDataTracking.setEditContext(db, "system", SOURCE, groupId = transaction)
            try {
                var detachedChain = false
                var ignored = false
                var threshold = 0
                var ignoreEnabled = false
                var startEventRequested = false
                var nativeCompletion: PlannedTimedSessionCompletion? = null
                var timedExpiry: JSONObject? = null
                val affected = linkedSetOf<Long>()
                val events = mutableListOf<TimeFenceEvent>()
                val at: Long
                val id: Long
                when (command) {
                    is SessionTransitionCommand.Start -> {
                        at = command.issuedAtMs
                        id = repository.insertSession(command.title, command.startMs, null, command.tagIds)
                        affected += id
                        if (chainStartId != null) root.put("activeChainRun", JSONObject().put("chainId", chainStartId).put("stepIndex", 0).put("currentSessionId", id))
                        val displayTitle = command.title.trim().ifBlank { command.tagIds.sorted().mapNotNull { tagId ->
                            snapshot.tags.firstOrNull { it.id == tagId }?.name?.trim()?.takeIf(String::isNotEmpty)
                        }.joinToString(" · ") }
                        startEventRequested = command.emitStart
                        if (startEventRequested) events += TimeFenceEvent(TimeFenceTrigger.ON_START, id, displayTitle, command.tagIds)
                    }
                    is SessionTransitionCommand.StartRandom -> {
                        at = command.issuedAtMs
                        val deadline = Math.addExact(command.startMs, command.targetMinutes.toLong() * 60_000L)
                        id = repository.insertSession("", command.startMs, null, emptySet(), expectedEndMsOverride = deadline)
                        check(!RandomTimerStore.isRandomSession(db, id)) { "Random run identity already exists" }
                        RandomTimerStore.saveRun(db, id, command.targetMinutes)
                        affected += id
                    }
                    is SessionTransitionCommand.Stop -> {
                        at = command.endMs
                        id = command.sessionId
                        affected += id
                        val session = requireNotNull(before)
                        ignoreEnabled = UiPrefsStore.getIgnoreShortSessions(context)
                        threshold = UiPrefsStore.getIgnoreShortSessionsThresholdSecs(context)
                        ignored = ignoreEnabled && threshold > 0 && at - session.startMs < threshold.toLong() * 1000L
                        if (ignored) {
                            check(repository.softDeleteSession(id))
                            // Preserve even unlinked binding identity for a future owner inverse.
                            HubContextRuntime.canonicalLifecycleChangedIfInitialized(HubEntityRef("timer", "session", id.toString()))
                        } else {
                            check(repository.updateSessionTimes(id, session.startMs, at))
                            val title = session.title.ifBlank { session.tagIds.sorted().mapNotNull { tagId ->
                                snapshot.tags.firstOrNull { it.id == tagId }?.name?.trim()?.takeIf(String::isNotEmpty)
                            }.joinToString(" · ") }
                            events += TimeFenceEvent(TimeFenceTrigger.ON_STOP, id, title, session.tagIds)
                        }
                        when (chainPlan) {
                            ChainAdvancePlan.Unchanged -> Unit
                            is ChainAdvancePlan.Completed -> root.remove("activeChainRun")
                            is ChainAdvancePlan.NextStep -> {
                                val nextId = repository.insertSession(chainPlan.title, at, null, chainPlan.tagIds)
                                affected += nextId
                                root.put("activeChainRun", JSONObject().put("chainId", chainPlan.previous.chainId)
                                    .put("stepIndex", chainPlan.stepIndex).put("currentSessionId", nextId))
                                events += TimeFenceEvent(TimeFenceTrigger.ON_START, nextId, chainPlan.title, chainPlan.tagIds)
                            }
                        }
                    }
                    is SessionTransitionCommand.DeleteRunning -> {
                        at = command.deletedAtMs
                        id = command.sessionId
                        affected += id
                        check(repository.softDeleteSession(id))
                        check(repository.readSessionById(id) == null) { "Session deletion did not persist" }
                        HubContextRuntime.canonicalLifecycleChangedIfInitialized(HubEntityRef("timer", "session", id.toString()))
                        detachedChain = snapshot.activeChainRun?.currentSessionId == id
                        if (detachedChain) root.remove("activeChainRun")
                    }
                    is SessionTransitionCommand.EditRunningMeta -> {
                        at = command.editedAtMs
                        id = command.sessionId
                        affected += id
                        val session = requireNotNull(before)
                        startEventRequested = shouldEmitStartForRunningSessionMetaUpdate(session, command.title, command.tagIds)
                        // Repository no-ops end their own nested transaction without
                        // success. Do not poison this outer command with such a child.
                        if (metadataNeedsWrite) check(repository.updateSessionMeta(id, command.title, command.tagIds))
                        val edited = requireNotNull(repository.readSessionById(id))
                        if (startEventRequested) {
                            val displayTitle = edited.title.trim().ifBlank { edited.tagIds.sorted().mapNotNull { tagId ->
                                snapshot.tags.firstOrNull { it.id == tagId }?.name?.trim()?.takeIf(String::isNotEmpty)
                            }.joinToString(" · ") }
                            events += TimeFenceEvent(TimeFenceTrigger.ON_START, id, displayTitle, edited.tagIds)
                        }
                    }
                }
                if (command is SessionTransitionCommand.Start || command is SessionTransitionCommand.StartRandom || command is SessionTransitionCommand.EditRunningMeta) {
                    val session = requireNotNull(repository.readSessionById(id))
                    val deadline = session.expectedEndMs
                    if (deadline != null && deadline <= at) {
                        // Preserve automatic expiry: close at the deadline, with no
                        // ON_STOP or chain advance, in the same owner transaction.
                        check(repository.updateSessionTimes(id, session.startMs, deadline))
                        val notificationType = if (RandomTimerStore.isRandomSession(db, session.id)) TimedTagNotificationType.NORMAL else
                            snapshot.tags.single { it.id in session.tagIds && !it.isDeleted && (it.timedDurationMinutes ?: 0) > 0 }.notificationType
                        timedExpiry = JSONObject().put("deadline_ms", deadline).put("notification_type", notificationType.name)
                        if (notificationType != TimedTagNotificationType.NONE) nativeCompletion = PlannedTimedSessionCompletion(session,
                            snapshot.tags.filter { it.id in session.tagIds }.toList())
                    }
                }
                val alertPlan = TimeFenceTransitionPolicy.plan(snapshot.timeFenceRules, events, at, snapshot.tags)
                if (alertPlan.effects.isNotEmpty()) {
                    // Preserve unknown rule fields while updating only state owned by Alerts.
                    val rules = requireNotNull(root.optJSONArray("timeFenceRules"))
                    for (index in 0 until rules.length()) {
                        val rule = rules.getJSONObject(index)
                        val proposed = alertPlan.rules.single { it.id == rule.getLong("id") }
                        rule.put("isEnabled", proposed.isEnabled).put("lastFiredAtMs", proposed.lastFiredAtMs ?: JSONObject.NULL)
                    }
                }
                val changedFields = buildList {
                    if (chainPlan !is ChainAdvancePlan.Unchanged || detachedChain || chainStartId != null) add("activeChainRun")
                    if (alertPlan.effects.isNotEmpty()) add("timeFenceRules")
                }
                if (changedFields.isNotEmpty()) {
                    // Fresh JSON read inside this SQL transaction; no cached whole-graph write.
                    db.execSQL("UPDATE snapshot SET json=?,saved_at_ms=? WHERE id=1", arrayOf<Any>(root.toString(), System.currentTimeMillis()))
                }
                SnapshotFieldRevisions.advanceGraphRevision(db)
                val afterRows = rows(db, affected)
                val journal = LocalHistoryStore.byTransaction(db, transaction)
                check(journal.isNotEmpty()) { "Missing transition journal" }
                val operation = when (command) {
                    is SessionTransitionCommand.Start -> if (chainStartId == null) "start" else "start_chain"
                    is SessionTransitionCommand.StartRandom -> "start_random"
                    is SessionTransitionCommand.Stop -> "stop"
                    is SessionTransitionCommand.DeleteRunning -> "delete"
                    is SessionTransitionCommand.EditRunningMeta -> "edit_metadata"
                }
                val name = when (command) {
                    is SessionTransitionCommand.Start -> command.title
                    is SessionTransitionCommand.StartRandom -> context.getString(com.example.multitimetracker.R.string.random_timer_start)
                    is SessionTransitionCommand.Stop -> requireNotNull(before).title
                    is SessionTransitionCommand.DeleteRunning -> requireNotNull(before).title
                    is SessionTransitionCommand.EditRunningMeta -> command.title.ifBlank { command.tagIds.sorted().mapNotNull { tagId ->
                        snapshot.tags.firstOrNull { it.id == tagId }?.name?.trim()?.takeIf(String::isNotEmpty)
                    }.joinToString(" · ") }
                }
                val baseVersion = when (command) { is SessionTransitionCommand.StartRandom -> 5; is SessionTransitionCommand.Start -> if (chainStartId == null) 3 else 7; is SessionTransitionCommand.EditRunningMeta -> 2; is SessionTransitionCommand.DeleteRunning -> 4; else -> 1 }
                val contextJson = JSONObject().put("owner_version", if (randomAnchor != null) 6 else baseVersion).put("runtime_state", "pending")
                    .put("external_effects", if (alertPlan.effects.isEmpty() && nativeCompletion == null) "none" else "pending")
                    .put("name", name).put("command", operation)
                    .put("start_event_requested", startEventRequested)
                    .put("requested_at_ms", at).put("ignored_short", ignored)
                    .put("ignore_short_enabled", ignoreEnabled).put("short_threshold_secs", threshold)
                    .put("session_rows_before", beforeRows).put("session_rows_after", afterRows)
                    .put("snapshot_fields_before", JSONObject().also { selected -> changedFields.forEach { field ->
                        selected.put(field, beforeFields.getJSONObject(field))
                    } }).put("snapshot_fields_after", fieldImages(root, changedFields))
                    .put("field_versions_before", beforeVersions).put("field_versions_after", versions(db, track = false))
                    .put("journal_sequences", JSONArray(journal.map { it.sequence }))
                    .put("planned_effects", JSONArray().also { array -> alertPlan.effects.forEach { array.put(effectJson(it)) } })
                if (command is SessionTransitionCommand.Start || command is SessionTransitionCommand.StartRandom || command is SessionTransitionCommand.EditRunningMeta) contextJson
                    .put("native_completion", nativeCompletion?.let(::nativeCompletionJson) ?: JSONObject.NULL)
                    .put(if (command is SessionTransitionCommand.EditRunningMeta) "metadata_expiry" else "start_expiry", timedExpiry ?: JSONObject.NULL)
                if (chainStartId != null) contextJson.put("chain_start_id", chainStartId)
                    .put("previous_chain_session", previousChainRows)
                    .put("previous_chain_sequence", previousChainSequence ?: JSONObject.NULL)
                if (randomAnchor != null) {
                    RandomTimerStore.requireNamespaceAnchor(db, randomAnchor, journal.first().sequence)
                    check(journal.none { it.table == "hub_preferences" }) { "Random session edit unexpectedly changed run state" }
                    contextJson.put("random_base_version", baseVersion).put("random_namespace_anchor", randomAnchor)
                        .put("native_completion", nativeCompletion?.let(::nativeCompletionJson) ?: JSONObject.NULL)
                }
                if (randomBefore != null) {
                    val randomAfter = RandomTimerStore.namespaceImage(db)
                    RandomTimerStore.requireNamespaceHistory(db, journal, randomBefore, randomAfter)
                    contextJson.put("random_runs_before", randomBefore).put("random_runs_after", randomAfter)
                }
                if (command is SessionTransitionCommand.DeleteRunning) contextJson
                    .put("native_completion", JSONObject.NULL)
                    .put("deletion_policy", "soft_delete_without_stop_or_advance")
                val event = MutationEventStore.append(db, MutationEventDraft(transactionId = transaction, module = "timer",
                    eventType = when (command) {
                        is SessionTransitionCommand.Start -> "timer.session.started"
                        is SessionTransitionCommand.StartRandom -> "timer.session.started"
                        is SessionTransitionCommand.Stop -> "timer.session.stopped"
                        is SessionTransitionCommand.DeleteRunning -> "timer.session.deleted"
                        is SessionTransitionCommand.EditRunningMeta -> "timer.session.edited"
                    },
                    entityType = "session", entityId = id.toString(), actorSource = SOURCE,
                    beforeJson = JSONObject().put("session", if (beforeRows.length() == 0) JSONObject.NULL else beforeRows.getJSONObject(0)).toString(),
                    afterJson = if (command is SessionTransitionCommand.DeleteRunning) null else JSONObject().put("session", afterRows.getJSONObject(0)).toString(), contextJson = contextJson.toString()))
                val canonical = CanonicalIdentityCapsule(context).canonicalId("sessions", id)
                db.execSQL("UPDATE mutation_events SET entity_kind='timer/session',canonical_id=? WHERE event_id=?", arrayOf(canonical, event.eventId))
                CommittedSessionTransition(transaction, id, affected.toSet(), alertPlan.effects,
                    SnapshotWriteFence.receipt(database, db), ignored, nativeCompletion)
            } finally {
                if (previousContext == null) GitDataTracking.clearEditContext(db)
                else GitDataTracking.setEditContext(db, previousContext[0]!!, previousContext[1]!!, previousContext[2], previousContext[3])
            }
        }
        if (result != null) {
            DatabaseGate.access {
                if (PersonalHubDatabase.get(context) !== result.version.database) throw StaleSnapshotWrite()
                check(MutationEventStore.byTransaction(database.openHelper.readableDatabase, result.transactionId)
                    .count { it.actorSource == SOURCE && it.actorType == "user" } == 1) { "Session owner outcome did not commit" }
            }
            PersistentMutationTracker.record(context, "SessionTransitions.commit")
        }
        return result
    }

    private fun validateTags(ids: Set<Long>, tags: List<Tag>) {
        require(ids.all { id -> id > 0 && tags.any { it.id == id && !it.isDeleted } }) { "Unavailable session tag" }
    }

    private fun root(db: SupportSQLiteDatabase) = db.query("SELECT json FROM snapshot WHERE id=1").use {
        check(it.moveToFirst()); JSONObject(it.getString(0))
    }

    private fun fieldImages(root: JSONObject, selectedFields: List<String>) = JSONObject().also { result -> selectedFields.forEach { field ->
        result.put(field, JSONObject().put("present", root.has(field)).put("value", root.opt(field) ?: JSONObject.NULL))
    } }.let { JSONObject(it.toString()) }

    private fun versions(db: SupportSQLiteDatabase, track: Boolean) = JSONObject().also { result ->
        (listOf("*") + fields).forEach { field ->
            val token = if (track) SnapshotFieldRevisions.track(db, field) else requireNotNull(SnapshotFieldRevisions.read(db, field))
            result.put(field, JSONObject().put("epoch", token.epoch).put("revision", token.revision))
        }
    }

    private fun editContext(db: SupportSQLiteDatabase): List<String?>? = db.query(
        "SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use {
        if (!it.moveToFirst()) null else (0..3).map { index -> if (it.isNull(index)) null else it.getString(index) }
    }

    internal fun rows(db: SupportSQLiteDatabase, ids: Set<Long>) = JSONArray().also { rows -> ids.sorted().forEach { id ->
        db.query("SELECT id,title,start_ms,end_ms,expected_end_ms,created_at_ms,updated_at_ms,deleted_at_ms,canonical_id FROM sessions WHERE id=?", arrayOf(id)).use { c ->
            check(c.moveToFirst())
            val row = JSONObject()
            c.columnNames.forEachIndexed { index, name -> row.put(name, when {
                c.isNull(index) -> JSONObject.NULL
                c.getType(index) == android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(index)
                else -> c.getString(index)
            }) }
            row.put("tag_ids", JSONArray().also { tags -> db.query("SELECT tag_id FROM session_tags WHERE session_id=? ORDER BY tag_id", arrayOf(id)).use {
                while (it.moveToNext()) tags.put(it.getLong(0))
            } })
            rows.put(row)
        }
    } }

    internal fun effectJson(effect: PlannedTimeFenceEffect) = JSONObject().put("state", "pending")
        .put("rule_id", effect.rule.id).put("message", effect.rule.message).put("trigger", effect.event.trigger.name)
        .put("session_id", effect.event.sessionId).put("session_title", effect.event.sessionTitle).put("title", effect.title)
        .put("tag_ids", JSONArray(effect.event.sessionTagIds.toList())).put("tag_names", JSONArray(effect.tagNames.toList()))
        .put("fired_at_ms", effect.firedAtMs)

    internal fun nativeCompletionJson(effect: PlannedTimedSessionCompletion) = JSONObject().put("state", "pending")
        .put("session_id", effect.session.id).put("title", effect.session.title).put("start_ms", effect.session.startMs)
        .put("deadline_ms", effect.session.expectedEndMs).put("tag_ids", JSONArray(effect.session.tagIds.sorted()))
        .put("tags", JSONArray().also { array -> effect.tags.sortedBy { it.id }.forEach { tag ->
            array.put(JSONObject().put("id", tag.id).put("name", tag.name).put("minutes", tag.timedDurationMinutes ?: JSONObject.NULL)
                .put("notification_type", tag.notificationType.name).put("deleted", tag.isDeleted))
        } })
}
