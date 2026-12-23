package com.gernalix.personalhub.bridge

import android.content.Context
import androidx.room.withTransaction
import com.example.multitimetracker.api.TimerDataEdits
import com.gernalix.luoghi.hub.PlacesDataEdits
import com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryChange
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import com.gernalix.personalhub.soldi.api.SoldiDataEdits
import com.supercontacts.app.api.PeopleDataEdits
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal object BridgeOperations {
    private const val ACTOR = "automation"
    private const val SOURCE = "data_bridge"
    private const val APPLY = "bridge:"
    private const val UNDO = "bridge-undo:"
    private val identifier = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val decimal = Regex("-?[0-9]{1,14}(\\.[0-9]{1,8})?")

    // Use fixed primary keys to verify authoritative readback. The same list limits
    // the journal effects permitted from supported owner actions.
    private val undoTables = setOf("finance_transactions", "contacts", "contact_fields",
        "contact_custom_field_definitions", "contact_events", "sessions")
    private val placeMergeTables = setOf("places", "place_aliases", "place_events", "place_links",
        "finance_transactions", "sex_encounters", "finance_stores", "finance_recurrences",
        "place_tag_cross_ref", "place_geofence_transition_log", "check_in_attempts", "check_in_attempt_candidates",
        "since_when_counters", "hub_context_members", "hub_entity_bindings", "hub_tag_assignments",
        "hub_external_identities", "hub_entity_aliases", "place_geo_metadata")
    private const val IMPORT_HISTORY = "places.import_history"
    private const val REVERT_HISTORY = "places.revert_import_history"
    private val journalTables = undoTables + placeMergeTables + "hub_preferences"
    private val actions = mapOf(
        "finance.set_amount" to listOf("key", "revision", "amount"),
        "people.create" to listOf("name", "note"),
        IMPORT_HISTORY to listOf("profile", "keys", "revision"),
        REVERT_HISTORY to listOf("profile", "keys", "revision", "batch"),
        "places.merge" to listOf("key", "revision", "source", "source_revision", "graph_revision"),
        "timer.set_closed_times" to listOf("key", "revision", "start_ms", "end_ms"),
        "people.save_local_field" to listOf("key", "revision", "definition", "title", "value", "description"),
        "people.delete_local_field" to listOf("key", "revision", "definition"),
    )

    private class Preview(val response: JSONObject) : RuntimeException()

    suspend fun execute(context: Context, grant: BridgeGrant, request: JSONObject, body: ByteArray): Any {
        val command = request.string("cmd", 32)
        if (command in setOf("preview", "apply", "undo")) bridgeRequire(grant.write, "write_denied")

        bridgeRequire(DatabaseStartupGate.status(context).ready, "database_unavailable")
        DatabaseVault.requireReplacementAvailable(context)
        if (command == "geofence_history") {
            // Same signed, profile-scoped grant as all bridge reads; no write grant or DB mutation.
            request.fields("cmd", "kind", "from_ms", "to_ms", "q", "before", "limit")
            val kind = request.string("kind", 20)
            bridgeRequire(kind in setOf("coverage", "transition", "notification", "visit"))
            val from = if (request.has("from_ms")) request.integer("from_ms") else 0L
            val to = if (request.has("to_ms")) request.integer("to_ms") else System.currentTimeMillis()
            val limit = if (request.has("limit")) request.integer("limit") else 10L
            val before = request.optionalString("before", if (kind == "visit") 39 else 19)
            bridgeRequire(from >= 0L && from <= to && limit in 1..50)
            if (before != null) {
                val parts = before.split(':')
                bridgeRequire(parts.size == (if (kind == "visit") 2 else 1) &&
                    parts.all { part -> part.toLongOrNull()?.let { it >= 0 && part == it.toString() } == true })
            }
            bridgeRequire(DatabaseProfiles.activeProfileId(context) == grant.profile, "wrong_profile")
            val response = GeofenceDiagnosticsAccess.read(context, grant.profile, kind, from, to,
                request.optionalString("q"), before, limit.toInt())
            bridgeRequire(DatabaseProfiles.activeProfileId(context) == grant.profile, "wrong_profile")
            return response
        }
        val database = PersonalHubDatabase.get(context)
        val merge = command in setOf("preview", "apply") && hasPlaceMerge(request)
        val history = if (command in setOf("preview", "apply")) historyRequest(request, grant.profile) else null
        suspend fun run(): Any {
            var timerChanged = false
            val result = database.withTransaction {
                DatabaseVault.requireReplacementAvailable(context)
                bridgeRequire(DatabaseProfiles.activeProfileId(context) == grant.profile, "wrong_profile")
                val db = database.openHelper.writableDatabase
                when (command) {
                    "status" -> {
                        request.fields("cmd")
                        JSONObject().put("protocol", BridgeProtocol.VERSION).put("schema_version", db.version)
                            .put("profile", grant.profile).put("read", true).put("write", grant.write)
                    }
                    "schema" -> {
                        request.fields("cmd")
                        JSONObject().put("entities", BridgeRead.schema(db)).put("actions", JSONObject(actions))
                            .put("read_commands", JSONObject().put("geofence_history", JSONObject()
                                .put("required", JSONArray(listOf("kind")))
                                .put("optional", JSONArray(listOf("from_ms", "to_ms", "q", "before", "limit")))
                                .put("kinds", JSONArray(listOf("coverage", "transition", "notification", "visit")))))
                    }
                    "search" -> BridgeRead.query(db, request)
                    "read" -> {
                        request.fields("cmd", "entity", "key")
                        val table = request.string("entity")
                        val row = BridgeRead.record(db, table, request.string("key"))
                            ?: throw BridgeFailure("not_found")
                        JSONObject().put("record", row).put("relations", BridgeRead.relations(db, table, row))
                            .also { if (table == "places") it.put("graph_revision", BridgeRead.historyHead(db)) }
                    }
                    "preview", "apply" -> apply(context, database, db, request, body, command == "preview", history)
                        .also { timerChanged = touchesTimer(it) }
                    "latest" -> {
                        request.fields("cmd")
                        val group = db.query(
                            "SELECT transaction_id FROM ${LocalHistoryStore.TABLE} WHERE actor=? AND source=? AND reverted_by IS NULL ORDER BY sequence DESC LIMIT 1",
                            arrayOf(ACTOR, SOURCE),
                        ).use { if (it.moveToFirst()) it.getString(0) else throw BridgeFailure("not_found") }
                        receipt(LocalHistoryStore.byTransaction(db, group))
                    }
                    "receipt", "verify" -> {
                        request.fields("cmd", "id")
                        val operation = operationId(request)
                        val rows = bridgeRows(db, operation)
                        val result = receipt(rows)
                        if (command == "verify") result.put("verified", verify(db, rows))
                        result
                    }
                    "undo" -> undo(database, db, request).also { timerChanged = touchesTimer(it) }
                    else -> throw BridgeFailure("unsupported_command")
                }
            }
            if (timerChanged) TimerDataEdits.notifyCommitted()
            return result
        }
        return try {
            if (merge || history != null) PlacesDataEdits.serializeMerge {
                val needsBackup = (command == "apply" || history != null) && database.withTransaction {
                    DatabaseVault.requireReplacementAvailable(context)
                    bridgeRequire(DatabaseProfiles.activeProfileId(context) == grant.profile, "wrong_profile")
                    val db = database.openHelper.writableDatabase
                    val operation = operationId(request)
                    val existing = LocalHistoryStore.byTransaction(db, APPLY + operation)
                    if (existing.isEmpty()) {
                        bridgeRequire(LocalHistoryStore.byTransaction(db, UNDO + operation).isEmpty(), "id_conflict")
                        if (history != null) history.validate(db) else validatePlaceMerge(db, request)
                    }
                    existing.isEmpty()
                }
                val backup = when {
                    !needsBackup -> null
                    history != null -> history.owner.prepare(context, command == "preview") ?: throw BridgeFailure("stale")
                    else -> PlacesDataEdits.preserveBeforeMerge(context)
                }
                currentCoroutineContext().ensureActive()
                val result = run() as JSONObject
                if (backup != null) result.put(if (history != null) "pre_history_backup" else "pre_merge_backup", backup)
                if (history != null && needsBackup && command == "apply") {
                    PlacesDataEdits.reconcileAfterHistory(context)
                }
                result
            } else run()
        } catch (preview: Preview) {
            preview.response
        }
    }

    internal fun hasHistoryAction(request: JSONObject): Boolean {
        val changes = request.optJSONArray("changes") ?: return false
        return (0 until changes.length()).any {
            val action = changes.optJSONObject(it)?.opt("action")
            action == IMPORT_HISTORY || action == REVERT_HISTORY
        }
    }

    private class HistoryRequest(
        val keys: List<String>, private val revision: String, val batch: String, val revert: Boolean,
    ) {
        val owner = PlacesDataEdits.ImportHistory(keys, batch, revert)

        fun validate(db: SupportSQLiteDatabase) {
            val accumulated = buildString {
                for (key in keys) {
                    val current = BridgeRead.record(db, "places", key) ?: throw BridgeFailure("not_found")
                    append(key).append(':').append(current.getString("revision")).append('\n')
                }
            }
            bridgeRequire(BridgeProtocol.sha256(accumulated.toByteArray()) == revision && owner.eligible(db), "stale")
        }

        fun verifyEffects(rows: List<LocalHistoryChange>) {
            // Exactly two journal entries per distinct UUID. No other preference can be targeted.
            bridgeRequire(rows.size == 2 * keys.size, "unexpected_effect")
            val expected = keys.toMutableSet()
            val markers = keys.mapTo(mutableSetOf()) { "places.collection.v1:$it" }
            for (row in rows) {
                val key = LocalHistoryStore.decodeValues(checkNotNull(row.afterKey ?: row.beforeKey)).single()
                bridgeRequire(key is String && when (row.table) {
                    "places" -> row.operation == "UPDATE" && row.columns == listOf("archived") && expected.remove(key)
                    "hub_preferences" -> row.operation == (if (revert) "DELETE" else "INSERT") &&
                        row.columns.toSet() == setOf("namespace", "json") && markers.remove(key)
                    else -> false
                }, "unexpected_effect")
            }
            bridgeRequire(expected.isEmpty() && markers.isEmpty(), "unexpected_effect")
        }
    }

    private fun historyRequest(request: JSONObject, profile: String): HistoryRequest? {
        if (!hasHistoryAction(request)) return null
        request.fields("cmd", "id", "changes")
        val changes = request.getJSONArray("changes")
        bridgeRequire(changes.length() == 1)
        val change = changes.getJSONObject(0)
        val action = change.string("action")
        change.fields("action", *actions.getValue(action).toTypedArray())
        bridgeRequire(change.string("profile") == profile, "wrong_profile")
        val ids = change.optJSONArray("keys") ?: throw BridgeFailure("invalid_request")
        bridgeRequire(ids.length() in 1..300)
        val keys = (0 until ids.length()).map {
            val key = ids.opt(it) as? String ?: throw BridgeFailure("invalid_request")
            bridgeRequire(identifier.matches(key))
            key
        }
        bridgeRequire(keys == keys.distinct().sorted(), "duplicate_target")
        val revert = action == REVERT_HISTORY
        val batch = if (revert) operationId(change, "batch") else operationId(request)
        return HistoryRequest(keys, change.string("revision", 64), batch, revert)
    }

    private fun hasPlaceMerge(request: JSONObject): Boolean {
        val changes = request.optJSONArray("changes") ?: return false
        return (0 until changes.length()).any { changes.optJSONObject(it)?.opt("action") == "places.merge" }
    }

    private fun validatePlaceMerge(db: SupportSQLiteDatabase, request: JSONObject): Pair<String, String> {
        request.fields("cmd", "id", "changes")
        val changes = request.optJSONArray("changes") ?: throw BridgeFailure("invalid_request")
        bridgeRequire(changes.length() == 1, "merge_requires_own_operation")
        val change = changes.optJSONObject(0) ?: throw BridgeFailure("invalid_request")
        change.fields("action", *actions.getValue("places.merge").toTypedArray())
        val target = change.string("key")
        val source = change.string("source")
        bridgeRequire(target != source)
        expected(db, "places", target, change)
        val sourceRow = BridgeRead.record(db, "places", source) ?: throw BridgeFailure("not_found")
        bridgeRequire(sourceRow.getString("revision") == change.string("source_revision", 64) &&
            BridgeRead.historyHead(db) == change.integer("graph_revision"), "stale")
        return target to source
    }

    private suspend fun apply(
        context: Context,
        database: PersonalHubDatabase,
        db: SupportSQLiteDatabase,
        request: JSONObject,
        body: ByteArray,
        preview: Boolean,
        history: HistoryRequest?,
    ): JSONObject {
        request.fields("cmd", "id", "changes")
        val operation = operationId(request)
        val hash = BridgeProtocol.sha256(body)
        val group = APPLY + operation
        bridgeRequire(LocalHistoryStore.byTransaction(db, UNDO + operation).isEmpty(), "id_conflict")
        val existing = LocalHistoryStore.byTransaction(db, group)
        if (existing.isNotEmpty()) {
            bridgeRequire(!preview && existing.all { it.actor == ACTOR && it.source == SOURCE && it.reason == hash }, "id_conflict")
            return receipt(existing).put("duplicate", true)
        }

        val changes = request.optJSONArray("changes") ?: throw BridgeFailure("invalid_request")
        bridgeRequire(changes.length() in 1..16)
        history?.validate(db)
        val placeMerge = if (hasPlaceMerge(request)) validatePlaceMerge(db, request) else null
        GitDataTracking.setEditContext(db, ACTOR, SOURCE, hash, group)
        val targets = JSONArray()
        val touched = mutableSetOf<Pair<String, String>>()
        for (index in 0 until changes.length()) {
            currentCoroutineContext().ensureActive()
            val change = changes.optJSONObject(index) ?: throw BridgeFailure("invalid_request")
            val action = change.string("action")
            val fields = actions[action] ?: throw BridgeFailure("unsupported_action")
            change.fields("action", *fields.toTypedArray())
            val target = when (action) {
                "finance.set_amount" -> {
                    val table = "finance_transactions"
                    val key = change.string("key").also { checkUnique(touched, table, it) }
                    val row = expected(db, table, key, change)
                    val amount = change.string("amount", 24)
                    bridgeRequire(decimal.matches(amount))
                    bridgeRequire(row.isNull("recurrenceId"), "unsupported_record")
                    SoldiDataEdits.changeLedgerAmount(database, key, amount)
                    BridgeRead.record(db, table, key)
                }
                IMPORT_HISTORY, REVERT_HISTORY -> {
                    val selection = checkNotNull(history)
                    selection.owner.apply(db)
                    JSONObject().put("batch", selection.batch).put("count", selection.keys.size)
                        .put("archived", !selection.revert)
                }
                "places.merge" -> {
                    val (target, source) = checkNotNull(placeMerge)
                    bridgeRequire(PlacesDataEdits.mergeWithoutScheduledEffects(context, database, target, source), "place_merge_conflict")
                    bridgeRequire(BridgeRead.record(db, "places", source) == null, "verification_failed")
                    BridgeRead.record(db, "places", target)
                }
                "timer.set_closed_times" -> {
                    val table = "sessions"
                    val key = change.string("key").also { checkUnique(touched, table, it) }
                    val row = expected(db, table, key, change)
                    val start = change.integer("start_ms")
                    val end = change.integer("end_ms")
                    bridgeRequire(start > 0 && end >= start && end <= System.currentTimeMillis())
                    bridgeRequire(!row.isNull("end_ms") && row.isNull("expected_end_ms"), "unsupported_record")
                    TimerDataEdits.editClosedTimesInTransaction(context, row.getLong("id"), start, end)
                    val after = checkNotNull(BridgeRead.record(db, table, key))
                    bridgeRequire(after.getLong("end_ms") == end && after.isNull("expected_end_ms"), "unsupported_record")
                    after
                }
                "people.create" -> {
                    val localId = PeopleDataEdits.create(database, change.string("name", 160),
                        change.optionalString("note", 2_000).orEmpty())
                    val key = db.query("SELECT public_id FROM contacts WHERE id=?", arrayOf(localId)).use {
                        check(it.moveToFirst())
                        it.getString(0)
                    }
                    BridgeRead.record(db, "contacts", key)
                }
                else -> {
                    val table = "contacts"
                    val key = change.string("key").also { checkUnique(touched, table, it) }
                    val row = expected(db, table, key, change)
                    bridgeRequire(row.isNull("archived_at"), "unsupported_record")
                    val contactId = row.getLong("id")
                    val definition = change.optionalString("definition")
                    if (definition != null) {
                        val current = BridgeRead.record(db, "contact_custom_field_definitions", definition)
                            ?: throw BridgeFailure("not_found")
                        bridgeRequire(!current.isNull("owner_contact_id") && current.getLong("owner_contact_id") == contactId &&
                            current.getString("kind") == "GENERIC", "unsupported_record")
                    }
                    if (action == "people.delete_local_field") {
                        PeopleDataEdits.deleteLocalField(database, contactId,
                            definition ?: throw BridgeFailure("invalid_request"))
                    } else {
                        PeopleDataEdits.saveLocalField(database, contactId, definition, change.string("title", 120),
                            change.optionalString("value", 2_000).orEmpty(),
                            change.optionalString("description", 2_000).orEmpty())
                    }
                    BridgeRead.record(db, table, key)
                }
            }
            targets.put(target ?: throw BridgeFailure("unavailable"))
        }
        val rows = LocalHistoryStore.byTransaction(db, group)
        bridgeRequire(rows.isNotEmpty(), "no_change")
        bridgeRequire(rows.all { it.actor == ACTOR && it.source == SOURCE && it.reason == hash }, "unexpected_effect")
        if (history != null) history.verifyEffects(rows) else {
            val allowed = if (placeMerge == null) undoTables else placeMergeTables
            bridgeRequire(rows.size <= 512 && rows.all { it.table in allowed }, "unexpected_effect")
        }
        currentCoroutineContext().ensureActive()
        val result = receipt(rows).put("targets", targets).put("preview", preview)
        if (preview) throw Preview(result)
        bridgeRequire(verify(db, rows), "verification_failed")
        return result.put("verified", true)
    }

    private fun touchesTimer(receipt: JSONObject): Boolean {
        val changes = receipt.getJSONArray("changes")
        return (0 until changes.length()).any { changes.getJSONObject(it).getString("entity") == "sessions" }
    }

    private fun checkUnique(seen: MutableSet<Pair<String, String>>, table: String, key: String) {
        bridgeRequire(seen.add(table to key), "duplicate_target")
    }

    private fun expected(db: SupportSQLiteDatabase, table: String, key: String, change: JSONObject): JSONObject {
        val row = BridgeRead.record(db, table, key) ?: throw BridgeFailure("not_found")
        bridgeRequire(change.string("revision", 64) == row.getString("revision"), "stale")
        return row
    }

    private fun operationId(request: JSONObject, field: String = "id"): String =
        request.string(field, 36).also {
            bridgeRequire(identifier.matches(it) && UUID.fromString(it).toString() == it)
        }

    private suspend fun undo(database: PersonalHubDatabase, db: SupportSQLiteDatabase, request: JSONObject): JSONObject {
        request.fields("cmd", "id", "operation")
        val id = operationId(request)
        val original = APPLY + operationId(request, "operation")
        val group = UNDO + id
        bridgeRequire(id != original.removePrefix(APPLY), "id_conflict")
        bridgeRequire(LocalHistoryStore.byTransaction(db, APPLY + id).isEmpty(), "id_conflict")
        val existing = LocalHistoryStore.byTransaction(db, group)
        if (existing.isNotEmpty()) {
            bridgeRequire(existing.all { it.actor == ACTOR && it.source == "hub_undo" && it.reason == original }, "id_conflict")
            return receipt(existing).put("duplicate", true)
        }
        val rows = LocalHistoryStore.byTransaction(db, original)
        bridgeRequire(rows.isNotEmpty(), "not_found")
        bridgeRequire(rows.none { it.revertedBy != null }, "already_undone")
        bridgeRequire(rows.all { it.table in undoTables }, "undo_not_supported")
        bridgeRequire(LocalHistoryUndoEngine.undoBridgeEdit(database, original, group) { changes ->
            changes.all { it.table in undoTables && it.revertedBy == null }
        }, "undo_conflict")
        val compensation = bridgeRows(db, id)
        bridgeRequire(verify(db, compensation), "verification_failed")
        return receipt(compensation).put("verified", true)
    }

    private fun bridgeRows(db: SupportSQLiteDatabase, id: String): List<LocalHistoryChange> {
        val rows = LocalHistoryStore.byTransaction(db, APPLY + id).ifEmpty {
            LocalHistoryStore.byTransaction(db, UNDO + id)
        }
        bridgeRequire(rows.isNotEmpty() && rows.all {
            it.actor == ACTOR && it.source in setOf(SOURCE, "hub_undo") && it.table in journalTables
        }, "not_found")
        return rows
    }

    private fun receipt(rows: List<LocalHistoryChange>): JSONObject {
        val first = rows.first()
        return JSONObject().put("id", first.transactionId.substringAfter(':')).put("history_id", first.transactionId)
            .put("actor", first.actor).put("source", first.source).put("time_ms", first.occurredAt)
            .put("undone_by", first.revertedBy ?: JSONObject.NULL)
            .put("undo_supported", first.source == SOURCE && rows.all { it.table in undoTables })
            .put("changes", JSONArray(rows.map {
                JSONObject().put("entity", it.table).put("action", it.operation).put("fields", JSONArray(it.columns))
                    .put("key", LocalHistoryStore.decodeValues(checkNotNull(it.afterKey ?: it.beforeKey)).let { keys ->
                        if (keys.size == 1) keys.single() else JSONArray(keys)
                    })
            }))
    }

    /** Compare the final journaled values against the same authoritative Room transaction. */
    private fun verify(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Boolean {
        if (rows.any { it.revertedBy != null }) return false
        val checkedFields = mutableMapOf<Pair<String, String>, MutableSet<String>>()
        val terminal = mutableSetOf<Pair<String, String>>()
        val primaryKeys = rows.map { it.table }.distinct().associateWith { SyncJournal.primaryKeys(db, it) }
        return rows.asReversed().all { row ->
            val encoded = checkNotNull(row.afterKey ?: row.beforeKey)
            val keys = LocalHistoryStore.decodeValues(encoded).toTypedArray()
            val where = primaryKeys.getValue(row.table).joinToString(" AND ") { "${BridgeRead.id(it)}=?" }
            val identity = row.table to encoded
            if (identity in terminal) return@all true
            val seen = checkedFields.getOrPut(identity) { mutableSetOf() }
            if (row.operation == "DELETE") {
                terminal += identity
                db.query("SELECT 1 FROM ${BridgeRead.id(row.table)} WHERE $where", keys)
                    .use { !it.moveToFirst() }
            } else {
                if (row.operation == "INSERT") terminal += identity
                val expected = LocalHistoryStore.payload(db, row, before = false) ?: return false
                val columns = expected.keys.filter(seen::add)
                if (columns.isEmpty()) return@all true
                // Column names come from PH's exact local-history triggers, never the request.
                val projection = columns.joinToString(",", transform = BridgeRead::id)
                db.query("SELECT $projection FROM ${BridgeRead.id(row.table)} WHERE $where", keys)
                    .use { cursor ->
                        cursor.moveToFirst() && columns.withIndex().all { (index, column) ->
                            BridgeRead.value(cursor, index) == (expected[column] ?: JSONObject.NULL)
                        }
                    }
            }
        }
    }
}
