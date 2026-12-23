package com.example.multitimetracker.persistence

import android.content.Context
import android.content.Intent
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.capsules.chains.public.ChainDefinitionChange
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONArray
import org.json.JSONObject

/** Definition-only owner. No session write, timer stop/start or alert delivery. */
internal object ChainDefinitionTransitions {
    private const val SOURCE = "timer_chain_definition"
    private val fields = listOf("chains", "activeChainRun")
    private val events = mapOf("create" to "definition_created", "update" to "edited", "delete" to "definition_deleted", "restore" to "definition_restored",
        "purge" to "purged", "purge_deleted" to "purged")

    fun change(context: Context, loaded: SnapshotWriteVersion, command: ChainDefinitionChange): CommittedSnapshotWrite<String>? {
        val result = DatabaseGate.access {
            val database = PersonalHubDatabase.get(context)
            if (database !== loaded.database) throw StaleSnapshotWrite()
            val db = database.openHelper.writableDatabase
            check(!db.inTransaction()) { "Chain definition must own its commit boundary" }
            db.beginTransaction()
            try {
                if (SnapshotFieldRevisions.read(db, "*") != loaded.revision) throw StaleSnapshotWrite()
                val root = root(db)
                val before = JSONObject(images(root).toString())
                val chains = definitions(root.getJSONArray("chains"))
                val id = when (command) {
                    is ChainDefinitionChange.Create -> {
                        val historical = db.query("SELECT COALESCE(MAX(CAST(entity_id AS INTEGER)),0) FROM mutation_events WHERE module='timer' AND entity_type='chain'")
                            .use { it.moveToFirst(); it.getLong(0) }
                        Math.addExact(maxOf(chains.maxOfOrNull { it.getLong("id") } ?: 0, historical), 1)
                    }
                    is ChainDefinitionChange.Update -> command.id
                    is ChainDefinitionChange.Delete -> command.id
                    is ChainDefinitionChange.Restore -> command.id
                    is ChainDefinitionChange.Purge -> command.id
                    ChainDefinitionChange.PurgeDeleted -> 0L
                }
                require(id >= 0)
                val old = chains.singleOrNull { it.getLong("id") == id }
                if (command !is ChainDefinitionChange.Create && command != ChainDefinitionChange.PurgeDeleted && old == null) return@access null
                val at = System.currentTimeMillis()
                val operation: String
                val name: String
                var removed = emptySet<Long>()
                when (command) {
                    is ChainDefinitionChange.Create -> {
                        operation = "create"; name = command.name.trim(); require(name.isNotEmpty())
                        validateTags(db, command.steps)
                        chains += JSONObject().put("id", id).put("name", name).put("steps", steps(command.steps, null))
                            .put("isDeleted", false)
                    }
                    is ChainDefinitionChange.Update -> {
                        operation = "update"; val target = requireNotNull(old); if (target.optBoolean("isDeleted")) return@access null
                        name = command.name.trim().ifBlank { target.getString("name") }
                        val originalSteps = target.getJSONArray("steps")
                        if (target.getString("name") == name && readSteps(originalSteps) == command.steps) return@access null
                        validateTags(db, command.steps)
                        val run = root.optJSONObject("activeChainRun")
                        if (run != null && run.getLong("chainId") == id && run.getInt("stepIndex") !in command.steps.indices) removed = setOf(id)
                        target.put("name", name).put("steps", steps(command.steps, originalSteps))
                    }
                    is ChainDefinitionChange.Delete -> {
                        operation = "delete"; val target = requireNotNull(old); name = target.getString("name")
                        if (target.optBoolean("isDeleted")) return@access null
                        target.put("isDeleted", true).put("deletedAtMs", at); removed = setOf(id)
                    }
                    is ChainDefinitionChange.Restore -> {
                        operation = "restore"; val target = requireNotNull(old); name = target.getString("name")
                        if (!target.optBoolean("isDeleted")) return@access null
                        validateTags(db, readSteps(target.getJSONArray("steps")))
                        target.put("isDeleted", false); target.remove("deletedAtMs")
                    }
                    is ChainDefinitionChange.Purge -> {
                        operation = "purge"; val target = requireNotNull(old); name = target.getString("name")
                        require(target.optBoolean("isDeleted"))
                        removed = setOf(id); chains.remove(target)
                    }
                    ChainDefinitionChange.PurgeDeleted -> {
                        operation = "purge_deleted"; name = "Deleted chains"
                        removed = chains.filter { it.optBoolean("isDeleted") }.map { it.getLong("id") }.toSet()
                        if (removed.isEmpty()) return@access null
                        chains.removeAll { it.getLong("id") in removed }
                    }
                }
                val run = root.optJSONObject("activeChainRun")
                val detached = run?.getLong("chainId") in removed
                val sessionId = if (detached) requireNotNull(run).getLong("currentSessionId") else null
                val session = SessionTransitions.rows(db, sessionId?.let(::setOf).orEmpty())
                val sequence = sessionId?.let { SessionTransitions.sessionJournalSequence(db, it) }
                if (detached) root.remove("activeChainRun")
                root.put("chains", JSONArray(chains.map { if (it.getLong("id") == id) canonical(it) else it }))
                val beforeVersions = versions(db, track = true)
                write(db, images(root))
                val transaction = MutationEventStore.newTransactionId()
                MutationEventStore.append(db, MutationEventDraft(transactionId = transaction, module = "timer", entityType = "chain",
                    entityId = id.toString(), eventType = "timer.chain.${events.getValue(operation)}", actorSource = SOURCE,
                    beforeJson = before.toString(), afterJson = images(root).toString(), contextJson = JSONObject()
                        .put("owner_version", 1).put("effects", "none").put("command", operation).put("name", name)
                        .put("before_versions", beforeVersions).put("after_versions", versions(db, track = false))
                        .put("detached_session", session).put("session_sequence", sequence ?: JSONObject.NULL).toString()))
                val receipt = SnapshotWriteFence.receipt(database, db)
                db.setTransactionSuccessful()
                CommittedSnapshotWrite(transaction, receipt)
            } finally { db.endTransaction() }
        }
        if (result != null) PersistentMutationTracker.record(context, "ChainDefinitionTransitions.change")
        return result
    }

    fun available(db: SupportSQLiteDatabase, transaction: String): Boolean = runCatching { inverse(db, transaction) != null }.getOrDefault(false)

    fun undo(context: Context, database: PersonalHubDatabase, transaction: String): Boolean {
        val success = DatabaseGate.access {
            if (PersonalHubDatabase.get(context) !== database) return@access false
            val db = database.openHelper.writableDatabase
            check(!db.inTransaction())
            db.beginTransaction()
            try {
                val restored = runCatching { inverse(db, transaction) }.getOrNull() ?: return@access false
                val event = MutationEventStore.byTransaction(db, transaction).single()
                val before = images(root(db))
                write(db, restored)
                MutationEventStore.append(db, MutationEventDraft(transactionId = MutationEventStore.newTransactionId(), module = "timer",
                    entityType = "chain", entityId = event.entityId, eventType = "timer.chain.definition_undone", actorSource = "hub_undo",
                    beforeJson = before.toString(), afterJson = restored.toString(), contextJson = JSONObject()
                        .put("name", JSONObject(event.contextJson).getString("name")).put("reverts_transaction", transaction).toString()))
                db.setTransactionSuccessful(); true
            } finally { db.endTransaction() }
        }
        if (success) {
            PersistentMutationTracker.record(context, "ChainDefinitionTransitions.undo")
            context.sendBroadcast(Intent(QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED).setPackage(context.packageName))
        }
        return success
    }

    private fun inverse(db: SupportSQLiteDatabase, transaction: String): JSONObject? {
        val event = MutationEventStore.byTransaction(db, transaction).singleOrNull() ?: return null
        if (event.actorType != "user" || event.actorSource != SOURCE || event.module != "timer" || event.entityType != "chain" || event.schemaVersion != 1) return null
        val proof = JSONObject(event.contextJson); val operation = proof.getString("command")
        if (proof.getInt("owner_version") != 1 || proof.getString("effects") != "none" || operation !in setOf("create", "update", "delete", "restore") || event.eventType != "timer.chain.${events.getValue(operation)}") return null
        val before = JSONObject(requireNotNull(event.beforeJson)); val after = JSONObject(requireNotNull(event.afterJson))
        require(images(root(db)).toString() == after.toString())
        val previousVersions = proof.getJSONObject("before_versions"); val currentVersions = versions(db, track = false)
        require(currentVersions.toString() == proof.getJSONObject("after_versions").toString())
        for (field in fields) {
            val old = previousVersions.getJSONObject(field); val new = currentVersions.getJSONObject(field)
            require(old.getString("epoch") == new.getString("epoch") && new.getLong("revision") - old.getLong("revision") == if (before.get(field).toString() == after.get(field).toString()) 0L else 1L)
        }
        val id = requireNotNull(event.entityId).toLong(); require(id > 0)
        val oldChains = definitions(before.getJSONArray("chains")); val newChains = definitions(after.getJSONArray("chains"))
        val target = newChains.single { it.getLong("id") == id }; val original = oldChains.singleOrNull { it.getLong("id") == id }
        require(oldChains.filterNot { it.getLong("id") == id }.map { it.toString() } == newChains.filterNot { it.getLong("id") == id }.map { it.toString() })
        if (operation == "create") {
            require(original == null && !target.getBoolean("isDeleted") && target.isNull("deletedAtMs") && before.get("activeChainRun").toString() == after.get("activeChainRun").toString())
            oldChains += canonical(JSONObject(target.toString()).put("isDeleted", true).put("deletedAtMs", System.currentTimeMillis()))
        } else {
            requireNotNull(original)
            val allowed = if (operation == "update") setOf("name", "steps") else setOf("isDeleted", "deletedAtMs")
            require(original.keys().asSequence().toSet() - allowed == target.keys().asSequence().toSet() - allowed)
            original.keys().asSequence().filterNot { it in allowed }.forEach { require(original.get(it).toString() == target.get(it).toString()) }
            when (operation) {
                "update" -> require(!original.getBoolean("isDeleted") && !target.getBoolean("isDeleted"))
                "delete" -> require(!original.getBoolean("isDeleted") && target.getBoolean("isDeleted") && target.getLong("deletedAtMs") > 0)
                "restore" -> require(original.getBoolean("isDeleted") && !target.getBoolean("isDeleted") && target.isNull("deletedAtMs") && before.get("activeChainRun").toString() == after.get("activeChainRun").toString())
            }
            if (!original.optBoolean("isDeleted")) validateTags(db, readSteps(original.getJSONArray("steps")))
        }
        val beforeRun = before.getJSONObject("activeChainRun"); val afterRun = after.getJSONObject("activeChainRun")
        if (beforeRun.toString() != afterRun.toString()) {
            require(operation in setOf("delete", "update") && beforeRun.getBoolean("present") && !afterRun.getBoolean("present") && afterRun.isNull("value"))
            val run = beforeRun.getJSONObject("value"); require(run.getLong("chainId") == id)
            if (operation == "update") require(run.getInt("stepIndex") !in readSteps(target.getJSONArray("steps")).indices)
            require(run.getInt("stepIndex") in readSteps(requireNotNull(original).getJSONArray("steps")).indices)
            val sessionId = run.getLong("currentSessionId"); val rows = proof.getJSONArray("detached_session")
            require(rows.length() == 1 && rows.getJSONObject(0).getLong("id") == sessionId && rows.getJSONObject(0).isNull("end_ms") && rows.getJSONObject(0).isNull("deleted_at_ms"))
            val deadline = rows.getJSONObject(0).opt("expected_end_ms")
            require(deadline == JSONObject.NULL || deadline is Number && deadline.toLong() > System.currentTimeMillis())
            require(SessionTransitions.rows(db, setOf(sessionId)).toString() == rows.toString() && SessionTransitions.sessionJournalSequence(db, sessionId) == proof.getLong("session_sequence"))
        } else require(proof.getJSONArray("detached_session").length() == 0 && proof.isNull("session_sequence"))
        return JSONObject(before.toString()).put("chains", JSONArray(oldChains))
    }

    private fun root(db: SupportSQLiteDatabase) = db.query("SELECT json FROM snapshot WHERE id=1").use { check(it.moveToFirst()); JSONObject(it.getString(0)) }
    private fun images(root: JSONObject) = JSONObject().put("chains", root.getJSONArray("chains")).put("activeChainRun", JSONObject()
        .put("present", root.has("activeChainRun")).put("value", root.opt("activeChainRun") ?: JSONObject.NULL))
    private fun versions(db: SupportSQLiteDatabase, track: Boolean) = JSONObject().also { json -> fields.forEach { field ->
        val v = requireNotNull(if (track) SnapshotFieldRevisions.track(db, field) else SnapshotFieldRevisions.read(db, field))
        json.put(field, JSONObject().put("epoch", v.epoch).put("revision", v.revision))
    } }
    private fun write(db: SupportSQLiteDatabase, value: JSONObject) {
        require(value.keys().asSequence().toSet() == fields.toSet())
        val run = value.getJSONObject("activeChainRun")
        if (run.getBoolean("present")) db.execSQL("UPDATE snapshot SET json=json_set(json,'$.chains',json(?),'$.activeChainRun',json(?)),saved_at_ms=? WHERE id=1",
            arrayOf<Any>(value.getJSONArray("chains").toString(), run.get("value").toString(), System.currentTimeMillis()))
        else db.execSQL("UPDATE snapshot SET json=json_remove(json_set(json,'$.chains',json(?)),'$.activeChainRun'),saved_at_ms=? WHERE id=1",
            arrayOf<Any>(value.getJSONArray("chains").toString(), System.currentTimeMillis()))
        check(images(root(db)).toString() == value.toString()) { "Chain definition did not persist" }
    }
    // Match SnapshotStore's known-key order and absent null deletedAtMs so an
    // ordinary unchanged save cannot look like a later definition mutation.
    private fun canonical(chain: JSONObject) = JSONObject().put("id", chain.getLong("id")).put("name", chain.getString("name"))
        .put("isDeleted", chain.optBoolean("isDeleted")).also { result ->
            if (!chain.isNull("deletedAtMs")) result.put("deletedAtMs", chain.getLong("deletedAtMs"))
            result.put("steps", chain.getJSONArray("steps"))
            chain.keys().asSequence().filterNot { it in setOf("id", "name", "isDeleted", "deletedAtMs", "steps") }
                .forEach { result.put(it, chain.get(it)) }
        }
    private fun definitions(array: JSONArray) = (0 until array.length()).map { array.getJSONObject(it) }.toMutableList().also { list ->
        require(list.all { it.getLong("id") > 0 } && list.map { it.getLong("id") }.distinct().size == list.size)
    }
    private fun readSteps(array: JSONArray) = (0 until array.length()).map { index -> array.getJSONObject(index).let { step ->
        TaskChainStep(step.optString("name"), step.optString("link"), (step.optJSONArray("tagIds") ?: JSONArray()).let { tags -> (0 until tags.length()).map { tags.getLong(it) }.toSet() })
    } }
    private fun steps(values: List<TaskChainStep>, old: JSONArray?) = JSONArray().also { result -> values.forEachIndexed { index, step ->
        result.put(JSONObject(old?.optJSONObject(index)?.toString() ?: "{}").put("name", step.name).put("link", step.link).put("tagIds", JSONArray(step.tagIds.sorted())))
    } }
    private fun validateTags(db: SupportSQLiteDatabase, steps: List<TaskChainStep>) {
        val live = SnapshotStore.readHistoryTags(db).filterNot { it.isDeleted }.map { it.id }.toSet()
        require(steps.all { step -> step.tagIds.all { it > 0 && it in live } })
    }
}
