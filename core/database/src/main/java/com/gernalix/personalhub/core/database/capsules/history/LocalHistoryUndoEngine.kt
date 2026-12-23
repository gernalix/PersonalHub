package com.gernalix.personalhub.core.database.capsules.history

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.HubActivityUndoConflict
import com.gernalix.personalhub.core.database.HubActivityUndoResult
import com.gernalix.personalhub.core.database.PersonalHubDatabase

/** Domain authorization for local metadata edits, followed by the atomic structural inverse.
 * Never authorize arbitrary journal rows merely because SQLite could reverse them.
 */
object LocalHistoryUndoEngine {
    private class DomainRejected : RuntimeException()

    /** Domain-only bridge. Callbacks run inside the same Room transaction, including
     * suspended owner reconciliation of derived database state. Android effects follow commit. */
    suspend fun undoAuthorized(
        database: PersonalHubDatabase,
        transactionId: String,
        authorize: (SupportSQLiteDatabase, List<LocalHistoryChange>) -> Boolean,
        verifyRestored: suspend (SupportSQLiteDatabase) -> Boolean,
    ): Boolean = try {
        database.withTransaction {
            val db = database.openHelper.writableDatabase
            if (!authorize(db, LocalHistoryStore.byTransaction(db, transactionId))) return@withTransaction false
            val coroutine = currentCoroutineContext()
            when (LocalHistoryInverse.execute(db, transactionId, checkCancelled = { coroutine.ensureActive() })) {
                is LocalInverseResult.Conflict -> false
                is LocalInverseResult.Verified -> {
                    if (!verifyRestored(db)) throw DomainRejected()
                    true
                }
            }
        }
    } catch (_: DomainRejected) { false }

    /** Reuse the structural inverse for bridge edits already authorized by the domain allowlist. */
    suspend fun undoBridgeEdit(
        database: PersonalHubDatabase,
        transactionId: String,
        operationId: String,
        authorize: (List<LocalHistoryChange>) -> Boolean,
    ): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        val rows = LocalHistoryStore.byTransaction(db, transactionId)
        if (rows.isEmpty() || rows.any { it.actor != "automation" || it.source != "data_bridge" } || !authorize(rows)) {
            return@withTransaction false
        }
        val coroutine = currentCoroutineContext()
        LocalHistoryInverse.execute(db, transactionId,
            provenance = LocalHistoryInverse.Compensation(operationId, "automation", transactionId),
            checkCancelled = { coroutine.ensureActive() }) is LocalInverseResult.Verified
    }

    private val editable = mapOf(
        "hub_resources" to setOf("title", "value", "updatedAt"),
        "hub_tags" to setOf("name", "normalized_name", "description", "icon", "color", "updated_at"),
    )
    private val protected = mapOf(
        "hub_resources" to setOf("kind", "persistedPermission", "createdAt"),
        "hub_tags" to setOf("namespace", "kind", "created_at"),
    )

    /** Cheap eligibility only. Current values and all inverse effects are rechecked on click. */
    fun available(db: SupportSQLiteDatabase, transactionId: String): Boolean {
        val rows = LocalHistoryStore.byTransaction(db, transactionId)
        if (rows.isEmpty()) return false
        if (rows.any { it.source == "people_custom_field" }) return customFieldAvailable(rows)
        return rows.all { row ->
            val allowed = editable[row.table] ?: return@all false
            row.actor == "user" && row.source !in setOf("hub_undo", "history_revert", "history_bulk_revert", "database_open") &&
                row.revertedBy == null && row.operation == "UPDATE" && row.beforeKey == row.afterKey &&
                row.beforeKey != null && row.columns.isNotEmpty() && allowed.containsAll(row.columns)
        }
    }

    private fun customFieldAvailable(rows: List<LocalHistoryChange>): Boolean =
        rows.any { it.table in setOf("contact_fields", "contact_custom_field_definitions") } &&
            rows.all { row ->
                row.actor == "user" && row.source == "people_custom_field" && row.revertedBy == null &&
                    row.columns.isNotEmpty() && when (row.table) {
                        "contact_custom_field_definitions" -> row.operation in setOf("INSERT", "DELETE") ||
                            (row.operation == "UPDATE" && setOf("title", "kind", "owner_contact_id", "position", "updated_at").containsAll(row.columns))
                        "contact_fields" -> row.operation in setOf("INSERT", "DELETE") ||
                            (row.operation == "UPDATE" && setOf("value", "description", "edited_at").containsAll(row.columns))
                        "contacts" -> row.operation == "UPDATE" && row.columns == listOf("updated_at")
                        "contact_events" -> row.operation == "INSERT"
                        else -> false
                    }
            }

    /** Reject a stale definition/value contract rather than reversing a shared field partially. */
    private fun customFieldContractUnchanged(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Boolean {
        val definitions = mutableSetOf<String>()
        val changedDefinitions = mutableSetOf<String>()
        fun key(row: LocalHistoryChange): Any? =
            LocalHistoryStore.decodeValues(requireNotNull(row.beforeKey ?: row.afterKey)).singleOrNull()
        fun customId(value: Any?): String? = (value as? String)?.takeIf { it.startsWith("custom:") }
        val end = rows.maxOf { it.sequence }
        for (row in rows) {
            when (row.table) {
                "contact_custom_field_definitions" -> {
                    val id = customId(key(row)) ?: return false
                    definitions += id
                    changedDefinitions += id
                }
                "contact_fields" -> {
                    val id = if (row.operation == "UPDATE") {
                        db.query("SELECT custom_definition_id FROM contact_fields WHERE id=?", arrayOf(key(row))).use {
                            if (it.moveToFirst() && !it.isNull(0)) customId(it.getString(0)) else null
                        }
                    } else {
                        val payload = LocalHistoryStore.payload(db, row, row.operation == "DELETE") ?: return false
                        customId(payload["custom_definition_id"])?.takeIf { it == payload["field_type"] }
                    } ?: return false
                    definitions += id
                }
                "contact_events" -> {
                    val payload = LocalHistoryStore.payload(db, row, false) ?: return false
                    if (customId(payload["field_type"]) == null) return false
                }
            }
        }
        for (id in definitions) {
            val encoded = db.query("SELECT 't'||hex(CAST(? AS BLOB))", arrayOf(id)).use {
                check(it.moveToFirst()); it.getString(0)
            }
            if (db.query("SELECT 1 FROM ${LocalHistoryStore.TABLE} WHERE table_name='contact_custom_field_definitions' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
                    arrayOf<Any?>(end, encoded, encoded)).use { it.moveToFirst() }) return false
            // Later child values may rely on a newly universal scope or a changed type.
            if (id in changedDefinitions && db.query("""
                SELECT 1 FROM contact_fields f JOIN ${LocalHistoryStore.TABLE} h
                  ON h.table_name='contact_fields' AND (h.before_key='i'||f.id OR h.after_key='i'||f.id)
                WHERE f.custom_definition_id=? AND h.sequence>? LIMIT 1
                """.trimIndent(), arrayOf<Any?>(id, end)).use { it.moveToFirst() }) return false
        }
        return true
    }

    // Run this only for the clicked Undo, inside its transaction.
    private fun ownerContractUnchanged(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Boolean =
        rows.groupBy { it.table to it.beforeKey }.all { (identity, edits) ->
            val (table, key) = identity
            val ownedColumns = protected.getValue(table) + edits.flatMap { it.columns }
            val lastSequence = edits.maxOf { it.sequence }
            db.query(
                "SELECT operation,columns FROM ${LocalHistoryStore.TABLE} WHERE table_name=? AND sequence>? AND (before_key=? OR after_key=?)",
                arrayOf<Any?>(table, lastSequence, key, key),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(0) != "UPDATE" || cursor.getString(1).split(',').any { it in ownedColumns }) {
                        return@use false
                    }
                }
                true
            }
        }

    suspend fun undo(database: PersonalHubDatabase, transactionId: String): HubActivityUndoResult = database.withTransaction {
        val db = database.openHelper.writableDatabase
        if (!available(db, transactionId)) return@withTransaction HubActivityUndoResult.Conflict(HubActivityUndoConflict.NOT_REVERSIBLE)
        val rows = LocalHistoryStore.byTransaction(db, transactionId)
        val unchanged = if (customFieldAvailable(rows)) {
            try { customFieldContractUnchanged(db, rows) } catch (_: IllegalArgumentException) { false }
        } else ownerContractUnchanged(db, rows)
        if (!unchanged) return@withTransaction HubActivityUndoResult.Conflict(HubActivityUndoConflict.STALE)
        val coroutine = currentCoroutineContext()
        when (val result = LocalHistoryInverse.execute(db, transactionId, checkCancelled = { coroutine.ensureActive() })) {
            is LocalInverseResult.Verified -> HubActivityUndoResult.Success(null)
            is LocalInverseResult.Conflict -> HubActivityUndoResult.Conflict(when (result.reason) {
                LocalInverseConflict.STALE -> HubActivityUndoConflict.STALE
                LocalInverseConflict.ALREADY_REVERTED -> HubActivityUndoConflict.ALREADY_REVERTED
                LocalInverseConflict.NOT_FOUND -> HubActivityUndoConflict.NOT_FOUND
                LocalInverseConflict.INVALID_PAYLOAD -> HubActivityUndoConflict.INVALID_PAYLOAD
                LocalInverseConflict.CONSTRAINT -> HubActivityUndoConflict.REFERENCED
                else -> HubActivityUndoConflict.NOT_REVERSIBLE
            })
        }
    }
}
