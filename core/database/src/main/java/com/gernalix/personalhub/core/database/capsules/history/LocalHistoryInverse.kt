package com.gernalix.personalhub.core.database.capsules.history

import android.content.ContentValues
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.PlaceCheckInCounts
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import java.nio.charset.CharacterCodingException
import java.util.UUID
import kotlinx.coroutines.CancellationException

internal enum class LocalInverseConflict {
    NOT_FOUND, ALREADY_REVERTED, NOT_REVERSIBLE, STALE, INVALID_PAYLOAD, CONSTRAINT, UNEXPECTED_EFFECT,
}

internal sealed interface LocalInverseResult {
    data class Verified(val applied: Boolean, val compensationTransaction: String?, val rows: Int, val tables: Set<String>) : LocalInverseResult
    data class Conflict(val reason: LocalInverseConflict) : LocalInverseResult
}

/**
 * Structural SQLite inverse used underneath domain Undo policies, never directly by the UI.
 * Collapses a transaction to its net rows, validates its final state before writing, and confines
 * trigger/cascade effects to those rows. Owners must reconcile runtime models and audit semantics.
 */
internal object LocalHistoryInverse {
    private class Refused(val reason: LocalInverseConflict) : RuntimeException()
    private data class Row(val table: String, val key: String)
    private data class ValueSource(val change: LocalHistoryChange, val before: Boolean)
    private class Plan(val table: String, val first: Long, var last: Long, val beforeKey: String?) {
        var afterKey: String? = null
        var before: MutableMap<String, ValueSource>? = if (beforeKey == null) null else linkedMapOf()
        var after: MutableMap<String, ValueSource>? = null
        val aliases = linkedSetOf<Row>()
    }

    data class Compensation(val group: String, val actor: String, val reason: String)

    fun execute(
        db: SupportSQLiteDatabase,
        transactionId: String,
        previewOnly: Boolean = false,
        provenance: Compensation? = null,
        checkCancelled: () -> Unit = {},
    ): LocalInverseResult {
        val ownsTransaction = !db.inTransaction()
        if (ownsTransaction) db.beginTransaction()
        val savepoint = "local_inverse_" + UUID.randomUUID().toString().replace("-", "")
        var savepointOpen = false
        var deferredBefore: Int? = null
        try {
            deferredBefore = db.query("PRAGMA defer_foreign_keys").use { check(it.moveToFirst()); it.getInt(0) }
            db.execSQL("SAVEPOINT $savepoint")
            savepointOpen = true
            checkCancelled()
            val changes = LocalHistoryStore.byTransaction(db, transactionId)
            if (changes.isEmpty()) refuse(LocalInverseConflict.NOT_FOUND)
            if (changes.any { it.revertedBy != null }) refuse(LocalInverseConflict.ALREADY_REVERTED)
            if (changes.any { it.source in setOf("hub_undo", "history_revert", "history_bulk_revert", "database_open") }) {
                refuse(LocalInverseConflict.NOT_REVERSIBLE)
            }
            val tables = db.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            val capturedTables = LocalHistoryStore.captureTables(tables)
            val columns = changes.map { it.table }.distinct().associateWith { table ->
                if (table !in capturedTables) refuse(LocalInverseConflict.INVALID_PAYLOAD)
                db.query("PRAGMA table_info(${id(table)})").use { cursor ->
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
                }
            }
            changes.forEach { change ->
                if (change.columns.isEmpty() || change.columns.distinct().size != change.columns.size ||
                    !columns.getValue(change.table).containsAll(change.columns)) refuse(LocalInverseConflict.INVALID_PAYLOAD)
                val shape = when (change.operation) {
                    "INSERT" -> change.beforeKey == null && change.afterKey != null
                    "UPDATE" -> change.beforeKey != null && change.afterKey != null
                    "DELETE" -> change.beforeKey != null && change.afterKey == null
                    else -> false
                }
                if (!shape || (change.operation != "UPDATE" && change.columns.toSet() != columns.getValue(change.table))) {
                    refuse(LocalInverseConflict.INVALID_PAYLOAD)
                }
                db.query("SELECT before_payload IS NULL,after_payload IS NULL,payload_version FROM ${LocalHistoryStore.TABLE} WHERE sequence=? AND event_id=?",
                    arrayOf<Any>(change.sequence, change.id)).use { cursor ->
                    if (!cursor.moveToFirst() || cursor.getInt(2) != LocalHistoryStore.FORMAT_VERSION ||
                        (cursor.getInt(0) == 1) != (change.operation == "INSERT") ||
                        (cursor.getInt(1) == 1) != (change.operation == "DELETE")) refuse(LocalInverseConflict.INVALID_PAYLOAD)
                }
            }
            val keys = columns.keys.associateWith { SyncJournal.primaryKeys(db, it).also { names ->
                if (names.isEmpty()) refuse(LocalInverseConflict.INVALID_PAYLOAD)
            } }
            val plans = collapse(changes).filterNot { plan ->
                plan.beforeKey == plan.afterKey && sameValues(values(db, plan.before), values(db, plan.after))
            }
            if (plans.isEmpty()) refuse(LocalInverseConflict.NOT_REVERSIBLE)
            verifyState(db, plans, keys, before = false, checkCancelled)
            val previousContext = db.query("SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use { c ->
                if (!c.moveToFirst()) null else Array<Any?>(4) { if (c.isNull(it)) null else c.getString(it) }
            }
            val previousMarker = db.query("SELECT original_activity_id FROM hub_activity_undo_context WHERE id=1").use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            val compensation = provenance?.group ?: "undo:" + UUID.randomUUID()
            GitDataTracking.setEditContext(db, provenance?.actor ?: "user", "hub_undo",
                provenance?.reason ?: "Undo logical transaction", compensation)
            db.execSQL("INSERT OR REPLACE INTO hub_activity_undo_context(id,original_activity_id) VALUES(1,?)", arrayOf("transaction:$transactionId"))
            db.execSQL("PRAGMA defer_foreign_keys=ON")

            // Remove new rows before reusing old keys; restore deleted parents in their original
            // BEFORE DELETE order. Constraint/trigger incompatibilities roll back the savepoint.
            val ordered = plans.filter { it.before == null }.sortedByDescending { it.last } +
                plans.filter { it.before != null && it.after != null }.sortedByDescending { it.last } +
                plans.filter { it.after == null }.sortedBy { it.first }
            for (plan in ordered) {
                checkCancelled()
                val primaryKeys = keys.getValue(plan.table)
                val before = values(db, plan.before)
                val after = values(db, plan.after)
                if (matchesState(db, plan, primaryKeys, before = true, before)) continue
                if (!matchesState(db, plan, primaryKeys, before = false, after)) refuse(LocalInverseConflict.STALE)
                when {
                    before == null -> {
                        blockUnjournaledReferences(db, plan, primaryKeys, capturedTables, tables)
                        if (db.delete(plan.table, where(primaryKeys), keyValues(plan.afterKey, primaryKeys)) != 1) {
                            refuse(LocalInverseConflict.STALE)
                        }
                    }
                    after == null -> {
                        if (before.keys != columns.getValue(plan.table)) refuse(LocalInverseConflict.INVALID_PAYLOAD)
                        if (db.insert(plan.table, SQLiteDatabase.CONFLICT_ABORT, contentValues(before)) == -1L) refuse(LocalInverseConflict.CONSTRAINT)
                    }
                    else -> if (db.update(plan.table, SQLiteDatabase.CONFLICT_ABORT, contentValues(before),
                        where(primaryKeys), keyValues(plan.afterKey, primaryKeys)) != 1) refuse(LocalInverseConflict.STALE)
                }
            }
            checkCancelled()
            verifyState(db, plans, keys, before = true, checkCancelled)
            val allowed = plans.flatMap { plan -> plan.aliases.map { it to plan } }.groupBy({ it.first }, { it.second })
            LocalHistoryStore.byTransaction(db, compensation).forEach { effect ->
                val candidates = effect.beforeKey?.let { allowed[Row(effect.table, it)] }.orEmpty() +
                    effect.afterKey?.let { allowed[Row(effect.table, it)] }.orEmpty()
                if (candidates.isEmpty()) refuse(LocalInverseConflict.UNEXPECTED_EFFECT)
                val expectedColumns = candidates.flatMap { it.before?.keys.orEmpty() + it.after?.keys.orEmpty() }.toSet()
                if (!expectedColumns.containsAll(effect.columns)) refuse(LocalInverseConflict.UNEXPECTED_EFFECT)
            }
            db.query("PRAGMA foreign_key_check").use { if (it.moveToFirst()) refuse(LocalInverseConflict.CONSTRAINT) }
            if (previewOnly) {
                db.execSQL("ROLLBACK TO SAVEPOINT $savepoint")
            } else {
                db.execSQL("UPDATE ${LocalHistoryStore.TABLE} SET reverted_by=? WHERE transaction_id=? AND reverted_by IS NULL",
                    arrayOf(compensation, transactionId))
                if ("hub_activity_log" in tables) {
                    db.execSQL("UPDATE hub_activity_log SET status='REVERTED',reverted_at=? WHERE group_id=? AND status='ACTIVE'",
                        arrayOf<Any>(System.currentTimeMillis(), transactionId))
                }
                GitDataTracking.clearEditContext(db)
                if (previousContext != null) db.execSQL(
                    "INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,?,?,?,?)", previousContext)
                db.execSQL("DELETE FROM hub_activity_undo_context WHERE id=1")
                if (previousMarker != null) db.execSQL("INSERT INTO hub_activity_undo_context(id,original_activity_id) VALUES(1,?)", arrayOf(previousMarker))
            }
            db.execSQL("RELEASE SAVEPOINT $savepoint")
            savepointOpen = false
            if (ownsTransaction) db.setTransactionSuccessful()
            return LocalInverseResult.Verified(!previewOnly, if (previewOnly) null else compensation, plans.size, plans.map { it.table }.toSet())
        } catch (error: Exception) {
            if (savepointOpen) {
                db.execSQL("ROLLBACK TO SAVEPOINT $savepoint")
                db.execSQL("RELEASE SAVEPOINT $savepoint")
                savepointOpen = false
            }
            return when (error) {
                is CancellationException -> throw error
                is Refused -> LocalInverseResult.Conflict(error.reason)
                is SQLiteConstraintException -> LocalInverseResult.Conflict(LocalInverseConflict.CONSTRAINT)
                is IllegalArgumentException, is IllegalStateException, is CharacterCodingException -> LocalInverseResult.Conflict(LocalInverseConflict.INVALID_PAYLOAD)
                else -> throw error
            }
        } finally {
            try {
                if (savepointOpen) {
                    db.execSQL("ROLLBACK TO SAVEPOINT $savepoint")
                    db.execSQL("RELEASE SAVEPOINT $savepoint")
                }
                if (deferredBefore != null) db.execSQL("PRAGMA defer_foreign_keys=$deferredBefore")
            } finally { if (ownsTransaction) db.endTransaction() }
        }
    }

    private fun collapse(changes: List<LocalHistoryChange>): List<Plan> {
        val active = mutableMapOf<Row, Plan>()
        val removed = mutableMapOf<Row, Plan>()
        val plans = mutableListOf<Plan>()
        for (change in changes) {
            val before = change.beforeKey?.let { Row(change.table, it) }
            val after = change.afterKey?.let { Row(change.table, it) }
            val plan = when (change.operation) {
                "INSERT" -> after?.let { removed.remove(it) }
                "UPDATE", "DELETE" -> before?.let { active.remove(it) }
                else -> refuse(LocalInverseConflict.INVALID_PAYLOAD)
            } ?: Plan(change.table, change.sequence, change.sequence, before?.key).also { plans += it }
            before?.let { plan.aliases += it }
            after?.let { plan.aliases += it }
            if (plan.before != null && change.operation != "INSERT") change.columns.forEach { column ->
                plan.before!!.putIfAbsent(column, ValueSource(change, true))
            }
            if (change.operation == "INSERT") plan.after = linkedMapOf()
            if (change.operation == "DELETE") {
                plan.after = null
                removed[requireNotNull(before)] = plan
            } else {
                if (plan.after == null) plan.after = linkedMapOf()
                change.columns.forEach { column -> plan.after!![column] = ValueSource(change, false) }
                if (active.put(requireNotNull(after), plan) != null) refuse(LocalInverseConflict.INVALID_PAYLOAD)
            }
            plan.afterKey = after?.key
            plan.last = change.sequence
        }
        return plans
    }

    private fun values(db: SupportSQLiteDatabase, sources: Map<String, ValueSource>?): Map<String, Any?>? {
        if (sources == null) return null
        val result = linkedMapOf<String, Any?>()
        sources.entries.groupBy { it.value }.forEach { (source, entries) ->
            val row = LocalHistoryStore.payload(db, source.change, source.before) ?: refuse(LocalInverseConflict.INVALID_PAYLOAD)
            entries.forEach { (column, _) ->
                if (!row.containsKey(column)) refuse(LocalInverseConflict.INVALID_PAYLOAD)
                result[column] = row[column]
            }
        }
        return result
    }

    private fun verifyState(db: SupportSQLiteDatabase, plans: List<Plan>, keys: Map<String, List<String>>, before: Boolean, checkCancelled: () -> Unit) {
        val present = plans.mapNotNull { plan -> (if (before) plan.beforeKey else plan.afterKey)?.let { Row(plan.table, it) } }.toSet()
        for (plan in plans) {
            checkCancelled()
            val primary = keys.getValue(plan.table)
            val expected = values(db, if (before) plan.before else plan.after)
            if (expected != null && !matchesState(db, plan, primary, before, expected)) refuse(LocalInverseConflict.STALE)
            for (row in plan.aliases) if (row !in present && exactRow(db, row.table, primary, row.key)) refuse(LocalInverseConflict.STALE)
        }
    }

    private fun matchesState(db: SupportSQLiteDatabase, plan: Plan, keys: List<String>, before: Boolean, expected: Map<String, Any?>?): Boolean {
        val key = if (before) plan.beforeKey else plan.afterKey
        if (expected == null) return !exactRow(db, plan.table, keys, key ?: (if (before) plan.afterKey else plan.beforeKey) ?: return true)
        if (key == null || !exactRow(db, plan.table, keys, key)) return false
        return expected.all { (column, value) -> matchesCell(db, plan.table, keys, key, column, value) }
    }

    private fun exactRow(db: SupportSQLiteDatabase, table: String, keys: List<String>, key: String): Boolean {
        val arguments = keyValues(key, keys)
        val exists = db.query("SELECT 1 FROM ${id(table)} WHERE ${where(keys)} LIMIT 2", arguments).use { cursor ->
            val first = cursor.moveToFirst()
            if (first && cursor.moveToNext()) refuse(LocalInverseConflict.INVALID_PAYLOAD)
            first
        }
        return exists && keys.indices.all { matchesCell(db, table, keys, key, keys[it], arguments[it]) }
    }

    private fun matchesCell(db: SupportSQLiteDatabase, table: String, keys: List<String>, key: String, column: String, expected: Any?): Boolean {
        val args = keyValues(key, keys)
        val field = id(column)
        val query = " FROM ${id(table)} WHERE ${where(keys)}"
        val metadata = db.query("SELECT typeof($field),length(CAST($field AS BLOB))$query", args).use { cursor ->
            if (!cursor.moveToFirst()) return false
            cursor.getString(0) to cursor.getLong(1)
        }
        when (expected) {
            null -> return metadata.first == "null"
            is Long -> return metadata.first == "integer" && db.query("SELECT $field$query", args).use { it.moveToFirst() && it.getLong(0) == expected }
            is Double -> return metadata.first == "real" && db.query("SELECT $field$query", args).use { it.moveToFirst() && it.getDouble(0).toBits() == expected.toBits() }
        }
        val bytes = when (expected) {
            is String -> if (metadata.first == "text") expected.toByteArray(Charsets.UTF_8) else return false
            is ByteArray -> if (metadata.first == "blob") expected else return false
            else -> refuse(LocalInverseConflict.INVALID_PAYLOAD)
        }
        if (metadata.second != bytes.size.toLong()) return false
        var offset = 0
        while (offset < bytes.size) {
            val chunkArgs = (listOf<Any?>(offset + 1, 256 * 1024) + args.toList()).toTypedArray()
            val chunk = db.query("SELECT substr(CAST($field AS BLOB),?,?)$query", chunkArgs).use { cursor ->
                if (!cursor.moveToFirst()) return false
                cursor.getBlob(0)
            }
            if (chunk.isEmpty() || offset + chunk.size > bytes.size) return false
            for (index in chunk.indices) if (bytes[offset + index] != chunk[index]) return false
            offset += chunk.size
        }
        return true
    }

    private fun blockUnjournaledReferences(db: SupportSQLiteDatabase, plan: Plan, keys: List<String>, captured: Set<String>, tables: Set<String>) {
        for (child in tables - captured) {
            if (child.startsWith("sqlite_")) continue
            // Only the reconstructible projection can cascade without a journal entry.
            if (plan.table == "places" && child == PlaceCheckInCounts.TABLE) continue
            val foreignKeys = db.query("PRAGMA foreign_key_list(${id(child)})").use { cursor ->
                buildList { while (cursor.moveToNext()) if (cursor.getString(2) == plan.table) add(
                    Triple(cursor.getInt(0), cursor.getString(3), cursor.getString(4))) }
            }
            foreignKeys.groupBy { it.first }.values.forEach { fields ->
                val predicates = fields.mapIndexed { index, (_, from, to) ->
                    "child.${id(from)}=parent.${id(to?.takeIf { it.isNotEmpty() } ?: keys[index])}"
                }.joinToString(" AND ")
                val rootWhere = keys.joinToString(" AND ") { "parent.${id(it)} IS ?" }
                db.query("SELECT 1 FROM ${id(child)} child JOIN ${id(plan.table)} parent ON $predicates WHERE $rootWhere LIMIT 1",
                    keyValues(plan.afterKey, keys)).use { if (it.moveToFirst()) refuse(LocalInverseConflict.CONSTRAINT) }
            }
        }
    }

    private fun keyValues(key: String?, keys: List<String>): Array<Any?> =
        LocalHistoryStore.decodeValues(key ?: refuse(LocalInverseConflict.INVALID_PAYLOAD)).also {
            if (it.size != keys.size) refuse(LocalInverseConflict.INVALID_PAYLOAD)
        }.toTypedArray()

    private fun sameValues(a: Map<String, Any?>?, b: Map<String, Any?>?): Boolean =
        if (a == null || b == null) a == b else a.keys == b.keys && a.all { (column, value) ->
            val other = b[column]
            if (value is ByteArray && other is ByteArray) value.contentEquals(other)
            else if (value is Double && other is Double) value.toBits() == other.toBits()
            else value == other
        }

    private fun contentValues(row: Map<String, Any?>) = ContentValues().also { values ->
        row.forEach { (column, value) ->
            id(column)
            when (value) {
                null -> values.putNull(column)
                is String -> values.put(column, value)
                is ByteArray -> values.put(column, value)
                is Long -> values.put(column, value)
                is Double -> values.put(column, value)
                else -> refuse(LocalInverseConflict.INVALID_PAYLOAD)
            }
        }
    }

    private fun where(keys: List<String>) = keys.joinToString(" AND ") { "${id(it)} IS ?" }
    private fun id(name: String): String {
        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
        return "`$name`"
    }
    private fun refuse(reason: LocalInverseConflict): Nothing = throw Refused(reason)
}
