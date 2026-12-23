package com.example.multitimetracker.persistence

import android.content.Context
import android.content.Intent
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevision
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONArray
import org.json.JSONObject

/** Chain stop owns only the association. It never stops/starts a session or emits an alert.
 * The partial write and complete owner outcome commit together; no cached graph is rewritten. */
internal object ChainRunTransitions {
    private const val SOURCE = "timer_chain_stop"
    private const val EVENT = "timer.chain.stopped"

    fun stop(context: Context, loaded: SnapshotWriteVersion, expected: ActiveChainRun): CommittedSnapshotWrite<String> {
        val result = DatabaseGate.access {
            val database = PersonalHubDatabase.get(context)
            if (database !== loaded.database) throw StaleSnapshotWrite()
            val db = database.openHelper.writableDatabase
            check(!db.inTransaction()) { "Chain stop must own its commit boundary" }
            db.beginTransaction()
            try {
                if (SnapshotFieldRevisions.read(db, "*") != loaded.revision) throw StaleSnapshotWrite()
                val root = root(db)
                val run = root.getJSONObject("activeChainRun")
                if (!validRun(run) ||
                    run.getLong("chainId") != expected.chainId || run.getInt("stepIndex") != expected.stepIndex ||
                    run.getLong("currentSessionId") != expected.currentSessionId) throw StaleSnapshotWrite()
                val chains = root.getJSONArray("chains")
                val chain = (0 until chains.length()).map(chains::getJSONObject)
                    .singleOrNull { it.getLong("id") == expected.chainId } ?: throw StaleSnapshotWrite()
                if (chain.optBoolean("isDeleted") || expected.stepIndex !in 0 until chain.getJSONArray("steps").length()) throw StaleSnapshotWrite()
                val session = session(db, expected.currentSessionId) ?: throw StaleSnapshotWrite()
                if (!session.isNull("end_ms") || !session.isNull("deleted_at_ms")) throw StaleSnapshotWrite()
                val beforeRevision = SnapshotFieldRevisions.track(db, "activeChainRun")
                val chainsRevision = SnapshotFieldRevisions.track(db, "chains")
                db.execSQL("UPDATE snapshot SET json=json_remove(json,'$.activeChainRun'),saved_at_ms=? WHERE id=1",
                    arrayOf(System.currentTimeMillis()))
                val afterRevision = requireNotNull(SnapshotFieldRevisions.read(db, "activeChainRun"))
                check(afterRevision != beforeRevision)
                val transaction = MutationEventStore.newTransactionId()
                MutationEventStore.append(db, MutationEventDraft(transactionId = transaction,
                    module = "timer", eventType = EVENT, entityType = "chain", entityId = expected.chainId.toString(),
                    actorSource = SOURCE,
                    beforeJson = JSONObject().put("activeChainRun", run).toString(),
                    afterJson = JSONObject().put("activeChainRun", JSONObject.NULL).toString(),
                    contextJson = JSONObject().put("owner_version", 1).put("effects", "none")
                        .put("name", chain.optString("name")).put("session", session)
                        .put("session_sequence", sessionSequence(db, expected.currentSessionId))
                        .put("chains_revision", json(chainsRevision))
                        .put("before_revision", json(beforeRevision)).put("after_revision", json(afterRevision)).toString()))
                val receipt = SnapshotWriteFence.receipt(database, db)
                db.setTransactionSuccessful()
                CommittedSnapshotWrite(transaction, receipt)
            } finally { db.endTransaction() }
        }
        PersistentMutationTracker.record(context, "ChainRunTransitions.stop")
        return result
    }

    fun available(db: SupportSQLiteDatabase, transaction: String): Boolean =
        runCatching { eligible(db, transaction) != null }.getOrDefault(false)

    /** Revalidate after acquiring the actual SQL write transaction. No generic row inverse. */
    fun undo(context: Context, database: PersonalHubDatabase, transaction: String): Boolean {
        val changed = DatabaseGate.access {
            if (PersonalHubDatabase.get(context) !== database) return@access false
            val db = database.openHelper.writableDatabase
            check(!db.inTransaction()) { "Chain Undo must own its commit boundary" }
            db.beginTransaction()
            try {
                val event = eligible(db, transaction) ?: return@access false
                val run = JSONObject(requireNotNull(event.beforeJson)).getJSONObject("activeChainRun")
                db.execSQL("UPDATE snapshot SET json=json_set(json,'$.activeChainRun',json(?)),saved_at_ms=? WHERE id=1",
                    arrayOf<Any>(run.toString(), System.currentTimeMillis()))
                MutationEventStore.append(db, MutationEventDraft(
                    transactionId = MutationEventStore.newTransactionId(), module = "timer",
                    eventType = "timer.chain.restored", entityType = "chain", entityId = event.entityId,
                    actorSource = "hub_undo", beforeJson = event.afterJson, afterJson = event.beforeJson,
                    contextJson = JSONObject().put("name", JSONObject(event.contextJson).optString("name"))
                        .put("reverts_transaction", transaction).toString()))
                db.setTransactionSuccessful()
                true
            } finally { db.endTransaction() }
        }
        if (changed) {
            PersistentMutationTracker.record(context, "ChainRunTransitions.undo")
            context.sendBroadcast(Intent(QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED).setPackage(context.packageName))
        }
        return changed
    }

    private fun eligible(db: SupportSQLiteDatabase, transaction: String): MutationEvent? {
        val event = MutationEventStore.byTransaction(db, transaction).singleOrNull() ?: return null
        if (event.module != "timer" || event.entityType != "chain" || event.schemaVersion != 1 ||
            event.eventType != EVENT || event.actorType != "user" || event.actorSource != SOURCE) return null
        val context = JSONObject(event.contextJson)
        if (context.getInt("owner_version") != 1 || context.getString("effects") != "none") return null
        val before = JSONObject(requireNotNull(event.beforeJson))
        val after = JSONObject(requireNotNull(event.afterJson))
        if (before.keys().asSequence().toSet() != setOf("activeChainRun") ||
            after.keys().asSequence().toSet() != setOf("activeChainRun") || !after.isNull("activeChainRun")) return null
        val run = before.getJSONObject("activeChainRun")
        if (!validRun(run)) return null
        val beforeRevision = revision(context.getJSONObject("before_revision"))
        val afterRevision = revision(context.getJSONObject("after_revision"))
        if (beforeRevision.epoch != afterRevision.epoch || beforeRevision.revision < 0 ||
            afterRevision.revision <= beforeRevision.revision || afterRevision.revision - beforeRevision.revision != 1L) return null
        val current = root(db)
        if ((current.has("activeChainRun") && !current.isNull("activeChainRun")) ||
            SnapshotFieldRevisions.read(db, "activeChainRun") != afterRevision ||
            SnapshotFieldRevisions.read(db, "chains") != revision(context.getJSONObject("chains_revision"))) return null
        val chains = current.getJSONArray("chains")
        val chain = (0 until chains.length()).map(chains::getJSONObject)
            .singleOrNull { it.getLong("id") == run.getLong("chainId") } ?: return null
        if (chain.optBoolean("isDeleted") || run.getInt("stepIndex") !in 0 until chain.getJSONArray("steps").length()) return null
        val id = run.getLong("currentSessionId")
        if (event.entityId != run.getLong("chainId").toString() ||
            sessionSequence(db, id) != context.getLong("session_sequence")) return null
        val currentSession = session(db, id) ?: return null
        if (!currentSession.isNull("end_ms") || !currentSession.isNull("deleted_at_ms") ||
            currentSession.toString() != context.getJSONObject("session").toString()) return null
        return event
    }

    private fun root(db: SupportSQLiteDatabase): JSONObject = db.query("SELECT json FROM snapshot WHERE id=1").use {
        check(it.moveToFirst()); JSONObject(it.getString(0))
    }

    private fun validRun(run: JSONObject): Boolean =
        run.keys().asSequence().toSet() == setOf("chainId", "stepIndex", "currentSessionId") &&
            run.keys().asSequence().all { run.opt(it) is Int || run.opt(it) is Long } &&
            run.getLong("chainId") > 0 && run.getLong("currentSessionId") > 0 &&
            run.getLong("stepIndex") in 0..Int.MAX_VALUE.toLong()

    private fun session(db: SupportSQLiteDatabase, id: Long): JSONObject? = db.query(
        "SELECT id,title,start_ms,end_ms,expected_end_ms,created_at_ms,updated_at_ms,deleted_at_ms,canonical_id FROM sessions WHERE id=?",
        arrayOf(id)).use { c ->
        if (!c.moveToFirst()) null else JSONObject().also { row ->
            c.columnNames.forEachIndexed { index, name -> row.put(name, when {
                c.isNull(index) -> JSONObject.NULL
                c.getType(index) == android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(index)
                else -> c.getString(index)
            }) }
            row.put("tag_ids", JSONArray().also { tags ->
                db.query("SELECT tag_id FROM session_tags WHERE session_id=? ORDER BY tag_id", arrayOf(id)).use {
                    while (it.moveToNext()) tags.put(it.getLong(0))
                }
            })
        }
    }

    private fun sessionSequence(db: SupportSQLiteDatabase, id: Long): Long = db.query(
        "SELECT COALESCE(MAX(sequence),0) FROM hub_local_changes WHERE " +
            "(table_name='sessions' AND (before_key=? OR after_key=?)) OR " +
            "(table_name='session_tags' AND (before_key LIKE ? OR after_key LIKE ?))",
        arrayOf("i$id", "i$id", "i$id:%", "i$id:%")).use { check(it.moveToFirst()); it.getLong(0) }

    private fun json(revision: SnapshotFieldRevision) = JSONObject().put("epoch", revision.epoch).put("revision", revision.revision)
    private fun revision(json: JSONObject) = SnapshotFieldRevision(json.getString("epoch"), json.getLong("revision"))
}
