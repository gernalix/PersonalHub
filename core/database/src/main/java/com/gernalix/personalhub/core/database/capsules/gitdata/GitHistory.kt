package com.gernalix.personalhub.core.database.capsules.gitdata

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubActivityUndoEngine
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.undoCompensationSources
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class GitRevertPreview(
    val eventId: String,
    val groupId: String?,
    val eventCount: Int,
    val tables: List<String>,
    val operations: List<String>,
    val safe: Boolean,
    val blockingReason: String?,
)

data class GitHistoryStats(
    val byAuthor: List<GitHistoryCount>,
    val byTable: List<GitHistoryCount>,
    val bySource: List<GitHistoryCount>,
    val mostRevisedEntities: List<GitHistoryCount>,
    val thisYearCount: Long,
    val averageFieldValueLifetimeHours: Long?,
)

data class GitHistoryDetail(
    val item: GitHistoryItem,
    val before: String?,
    val after: String?,
)

/**
 * Local History, provenance, statistics and granular revert over preserved events.
 * No remote repository, token, network fallback or revision transport.
 */
object GitHistory {
    private val displayRebuildAttempted = java.util.concurrent.atomic.AtomicBoolean(false)

    fun recentForDisplay(context: Context, limit: Int = 1000): List<GitHistoryItem> {
        val rows = recent(context, limit)
        val missing = rows.filter { it.displayBefore == null && it.displayAfter == null }
        if (missing.isNotEmpty() && displayRebuildAttempted.compareAndSet(false, true)) {
            runCatching { fillMissingDisplayProjection(context.applicationContext, missing) }
            return recent(context, limit)
        }
        return rows
    }

    private fun fillMissingDisplayProjection(context: Context, missing: List<GitHistoryItem>) {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        missing.forEach { item ->
            val event = loadEvent(context, item)
            val changed = event.optJSONArray("changed_columns") ?: JSONArray()
            val columns = buildList {
                for (index in 0 until changed.length()) add(changed.getString(index))
            }.joinToString(",")
            GitHistoryStore.updateDisplayProjection(
                db, item.id,
                GitHistoryStore.projectJson(event.optJSONObject("before"), columns),
                GitHistoryStore.projectJson(event.optJSONObject("after"), columns),
            )
        }
    }

    fun recent(
        context: Context,
        limit: Int = 200,
        author: String? = null,
        table: String? = null,
        rowKey: String? = null,
    ): List<GitHistoryItem> = DatabaseGate.access {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        GitHistoryStore.recent(db, limit, author, table, rowKey)
    }

    fun blame(
        context: Context,
        table: String,
        rowKey: String,
        column: String? = null,
        limit: Int = 100,
    ): List<GitHistoryItem> =
        recent(context, limit, table = table, rowKey = rowKey).filter { item ->
            column == null || item.changedColumns.split(',').contains(column)
        }

    fun detail(context: Context, eventId: String): GitHistoryDetail {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val item = GitHistoryStore.find(db, eventId)
            ?: error("History event is not indexed on this device")
        val event = loadEvent(context.applicationContext, item)
        return GitHistoryDetail(
            item = item,
            before = event.optJSONObject("before")?.toString(2),
            after = event.optJSONObject("after")?.toString(2),
        )
    }

    fun stats(context: Context): GitHistoryStats = DatabaseGate.access {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val startOfYear = java.time.LocalDate.now()
            .withDayOfYear(1)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        GitHistoryStats(
            byAuthor = GitHistoryStore.countsByAuthor(db),
            byTable = GitHistoryStore.countsByTable(db),
            bySource = GitHistoryStore.countsBySource(db),
            mostRevisedEntities = GitHistoryStore.countsByEntity(db),
            thisYearCount = GitHistoryStore.countSince(db, startOfYear),
            averageFieldValueLifetimeHours = GitHistoryStore
                .averageFieldValueLifetimeMs(db)
                ?.div(60L * 60L * 1000L),
        )
    }

    fun previewRevert(context: Context, eventId: String): GitRevertPreview {
        val app = context.applicationContext
        val live = PersonalHubDatabase.get(app).openHelper.writableDatabase
        GitHistoryStore.install(live)
        val selected = GitHistoryStore.find(live, eventId)
            ?: error("History event is not indexed on this device")
        val items = selected.groupId
            ?.let { GitHistoryStore.byGroup(live, it) }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(selected)
        val domainBlock = domainRevertBlock(live, items)
        if (domainBlock != null) return revertPreview(eventId, selected.groupId, items, domainBlock)
        val payloads = items.associateWith { loadEvent(app, it) }
        val stage = DatabaseVault.backupCurrent(app)
        val failure = try {
            val temporary = PersonalHubDatabase.openTemporary(app, stage.absolutePath)
            try {
                val db = temporary.openHelper.writableDatabase
                runCatching {
                    db.beginTransaction()
                    try {
                        val ordered = items.sortedWith(
                            compareByDescending<GitHistoryItem> { it.occurredAt }
                                .thenByDescending { it.id },
                        )
                        verifiedInverseOrder(app, db, ordered, payloads).forEach { item ->
                            applyInverse(app, db, item, requireNotNull(payloads[item]))
                        }
                        db.query("PRAGMA foreign_key_check").use {
                            require(!it.moveToFirst()) {
                                "Revert would break database relationships"
                            }
                        }
                    } finally {
                        db.endTransaction()
                    }
                }.exceptionOrNull()
            } finally {
                temporary.close()
            }
        } finally {
            stage.delete()
            listOf("-wal", "-shm", "-journal").forEach {
                java.io.File(stage.path + it).delete()
            }
        }
        return revertPreview(eventId, selected.groupId, items, failure?.message ?: failure?.javaClass?.simpleName)
    }

    /** Protect domain effects and relationships that row images and foreign keys cannot check. */
    internal fun domainRevertBlock(db: SupportSQLiteDatabase, items: Collection<GitHistoryItem>): String? {
        val tables = items.map { it.table.lowercase(java.util.Locale.ROOT) }.toSet()
        val events = items.asSequence().mapNotNull { it.groupId }.distinct()
            .flatMap { MutationEventStore.byTransaction(db, it) }.toList()
        return when {
            items.any { it.source in undoCompensationSources } || events.any { it.actorSource in undoCompensationSources } ->
                "An Undo compensation cannot be reverted"
            items.any { it.revertedBy != null } ->
                "At least one part of this logical edit was already reverted"
            tables.any { it in setOf("sessions", "session_tags", "snapshot") } || events.any { it.module == "timer" } ->
                "This edit requires Timer-owned Undo; a database-only revert cannot restore timer effects"
            "intake_events" in tables || events.any { it.eventType.startsWith("substances.intake.") } ->
                "This edit requires intake-owned Undo; a database-only revert cannot compensate stock and prescriptions"
            "wordpulse_sessions" in tables || events.any { it.eventType.startsWith("wordpulse.word_session.") } ->
                "WordPulse session changes require the owner to preserve samples and current session state"
            items.any { it.table == "hub_preferences" &&
                runCatching { SyncJournal.keyValues(it.rowKey).singleOrNull() }.getOrNull() == "shipments.v1" } ->
                "Shipment history cannot roll back reminder receipts or external effects"
            else -> null
        }
    }

    private fun revertPreview(eventId: String, groupId: String?, items: List<GitHistoryItem>, failure: String?) = GitRevertPreview(
        eventId = eventId,
        groupId = groupId,
        eventCount = items.size,
        tables = items.map { it.table }.distinct().sorted(),
        operations = items.groupingBy { it.operation.uppercase() }.eachCount().toSortedMap()
            .map { (operation, count) -> "$operation:$count" },
        safe = failure == null,
        blockingReason = failure,
    )

    fun revertEvent(context: Context, eventId: String) {
        val app = context.applicationContext
        val db = PersonalHubDatabase.get(app).openHelper.writableDatabase
        GitHistoryStore.install(db)
        val selected = GitHistoryStore.find(db, eventId)
            ?: error("History event is not indexed on this device")
        val items = selected.groupId
            ?.let { GitHistoryStore.byGroup(db, it) }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(selected)
        val domainBlock = domainRevertBlock(db, items)
        require(domainBlock == null) { requireNotNull(domainBlock) }
        val payloads = items.associateWith { loadEvent(app, it) }
        val group = "revert:" + eventId + ":" + UUID.randomUUID().toString()
        db.beginTransaction()
        try {
            GitDataTracking.setEditContext(
                db = db,
                author = "user",
                source = "history_revert",
                reason = if (items.size == 1) {
                    "Revert history event $eventId"
                } else {
                    "Revert logical edit " + requireNotNull(selected.groupId)
                },
                groupId = group,
            )
            // Undo multi-row logical edits in reverse order to preserve dependency direction.
            val ordered = items.sortedWith(
                compareByDescending<GitHistoryItem> { it.occurredAt }.thenByDescending { it.id },
            )
            verifiedInverseOrder(app, db, ordered, payloads).forEach { item ->
                applyInverse(app, db, item, requireNotNull(payloads[item]))
            }
            db.query("PRAGMA foreign_key_check").use {
                require(!it.moveToFirst()) { "Revert would break database relationships" }
            }
            items.forEach { GitHistoryStore.markReverted(db, it.id, group) }
            db.setTransactionSuccessful()
        } finally {
            GitDataTracking.clearEditContext(db)
            db.endTransaction()
        }
    }

    fun revertAuthorRange(
        context: Context,
        author: String,
        fromMs: Long,
        toMs: Long = System.currentTimeMillis(),
    ): Int {
        require(author.matches(Regex("[A-Za-z0-9._:-]{1,96}")))
        require(fromMs <= toMs)
        val app = context.applicationContext
        val db = PersonalHubDatabase.get(app).openHelper.writableDatabase
        GitHistoryStore.install(db)
        val selected = GitHistoryStore.between(db, fromMs, toMs, limit = 5000)
            .filter { it.author == author && it.revertedBy == null }
        if (selected.isEmpty()) return 0

        val expanded = linkedMapOf<String, GitHistoryItem>()
        selected.forEach { item ->
            val logical = item.groupId?.let { GitHistoryStore.byGroup(db, it) }.orEmpty()
            (logical.ifEmpty { listOf(item) }).forEach { member ->
                expanded[member.id] = member
            }
        }
        val domainBlock = domainRevertBlock(db, expanded.values)
        require(domainBlock == null) { requireNotNull(domainBlock) }
        val items = expanded.values.filter { it.revertedBy == null }.sortedWith(
            compareByDescending<GitHistoryItem> { it.occurredAt }.thenByDescending { it.id },
        )
        val payloads = items.associateWith { loadEvent(app, it) }
        val revertGroup = "bulk-revert:" + author + ":" + UUID.randomUUID().toString()

        db.beginTransaction()
        try {
            GitDataTracking.setEditContext(
                db = db,
                author = "user",
                source = "history_bulk_revert",
                reason = "Bulk revert of " + author + " edits since " + fromMs,
                groupId = revertGroup,
            )
            verifiedInverseOrder(app, db, items, payloads).forEach { item ->
                applyInverse(app, db, item, requireNotNull(payloads[item]))
            }
            db.query("PRAGMA foreign_key_check").use {
                require(!it.moveToFirst()) { "Bulk revert would break database relationships" }
            }
            items.forEach { GitHistoryStore.markReverted(db, it.id, revertGroup) }
            db.setTransactionSuccessful()
        } finally {
            GitDataTracking.clearEditContext(db)
            db.endTransaction()
        }
        return items.size
    }

    /**
     * Returns history events in a time window. This powers "what happened that day?" and
     * data-debugging/bisect workflows without scanning Git on every query.
     */
    fun eventsBetween(
        context: Context,
        fromMs: Long,
        toMs: Long,
        table: String? = null,
        limit: Int = 1000,
    ): List<GitHistoryItem> = DatabaseGate.access {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        GitHistoryStore.install(db)
        GitHistoryStore.between(db, fromMs, toMs, table, limit)
    }

    fun suspectChanges(
        context: Context,
        table: String,
        knownGoodMs: Long,
        knownBadMs: Long,
    ): List<GitHistoryItem> {
        require(knownGoodMs <= knownBadMs)
        return eventsBetween(context, knownGoodMs, knownBadMs, table, 5000)
    }

    private fun loadEvent(context: Context, item: GitHistoryItem): JSONObject {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val event = ArchivedHistoryStore.event(db, item.id)
            ?: error("Historical details have not been preserved locally")
        return verifiedIndexedEvent(item, event)
    }

    private fun verifiedIndexedEvent(item: GitHistoryItem, event: JSONObject): JSONObject {
        val group = event.optString("group_id").takeIf { it.isNotBlank() && it != "null" }
        require(event.getString("event_id") == item.id && event.getLong("timestamp_ms") == item.occurredAt &&
            event.getString("table") == item.table && event.getString("operation").equals(item.operation, ignoreCase = true) &&
            event.getString("row_key") == item.rowKey && group == item.groupId) {
            "History payload differs from indexed identity"
        }
        return event
    }

    private data class UpdateEvidence(val key: String, val columns: List<String>, val anchor: Long?)

    private fun verifiedInverseOrder(
        context: Context,
        db: SupportSQLiteDatabase,
        ordered: List<GitHistoryItem>,
        payloads: Map<GitHistoryItem, JSONObject>,
    ): List<GitHistoryItem> {
        // Legacy projections can have source=unknown even when the verified archive retains it.
        require(payloads.values.none { it.optString("source") == "backup_restore" }) {
            "Restored file references cannot be reverted to their original device"
        }
        val edits = ordered.filter { it.operation.equals("UPDATE", ignoreCase = true) }
        val groupChanges = edits.mapNotNull { it.groupId }.distinct().associateWith { LocalHistoryStore.byTransaction(db, it) }
        val updates = edits.associateWith { item ->
            val event = payloads.getValue(item)
            val columns = event.getJSONArray("changed_columns").let { changed -> List(changed.length()) { changed.getString(it) } }
            require(columns.isNotEmpty() && columns.distinct().size == columns.size) { "Invalid changed fields" }
            val key = LocalHistoryStore.encodeKey(db, SyncJournal.keyValues(item.rowKey))
            val localGroup = groupChanges[item.groupId].orEmpty()
            val sameRow = localGroup
                .filter { it.table == item.table && (it.beforeKey == key || it.afterKey == key) }
            val anchor = if (localGroup.isEmpty()) null else sameRow.singleOrNull { local ->
                local.operation == "UPDATE" && local.beforeKey == key && local.afterKey == key &&
                    local.actor == item.author && local.source == item.source && local.revertedBy == null &&
                    local.columns.toSet() == columns.toSet() &&
                    matches(context, item, event.optJSONObject("before"), LocalHistoryStore.payload(db, local, before = true).orEmpty(), columns) &&
                    matches(context, item, event.optJSONObject("after"), LocalHistoryStore.payload(db, local, before = false).orEmpty(), columns)
            }?.sequence ?: throw IllegalArgumentException("Archive edit cannot be attributed to one local change")
            UpdateEvidence(key, columns, anchor)
        }
        updates.filterValues { it.anchor != null }.keys.mapNotNull { it.groupId }.distinct().forEach { group ->
            val selected = updates.filterKeys { it.groupId == group }.values.mapNotNull { it.anchor }.toSet()
            require(selected == groupChanges.getValue(group).map { it.sequence }.toSet()) {
                "The archive does not prove the complete local change group"
            }
        }
        val order = if (updates.size == ordered.size && updates.values.all { it.anchor != null }) {
            ordered.sortedByDescending { updates.getValue(it).anchor }
        } else ordered
        val covered = mutableSetOf<Long>()
        for (item in order) {
            val edit = updates[item] ?: continue
            db.query(
                "SELECT sequence,operation,columns,before_key,after_key FROM ${LocalHistoryStore.TABLE} " +
                    "WHERE table_name=? AND sequence>? AND (before_key=? OR after_key=?) ORDER BY sequence",
                arrayOf<Any>(item.table, edit.anchor ?: 0L, edit.key, edit.key),
            ).use { rows ->
                while (rows.moveToNext()) {
                    if (rows.getLong(0) in covered) continue
                    // A legacy archive may predate the row's first local materialization.
                    if (edit.anchor == null && rows.isFirst && rows.getString(1) == "INSERT") continue
                    require(rows.getString(1) == "UPDATE" && rows.getString(3) == edit.key && rows.getString(4) == edit.key &&
                        rows.getString(2).split(',').none { it in edit.columns }) {
                        "Cannot revert update: local history records a conflicting edit"
                    }
                }
            }
            edit.anchor?.let { require(covered.add(it)) { "Two archived edits claim one local change" } }
        }
        return order
    }

    private fun applyInverse(
        context: Context,
        db: SupportSQLiteDatabase,
        item: GitHistoryItem,
        event: JSONObject,
    ) {
        val table = item.table
        GitDataFormat.requireSafeIdentifier(table)
        require(table !in SyncJournal.excluded && table !in GitDataTracking.operationalTables)
        val keys = SyncJournal.primaryKeys(db, table)
        require(keys.isNotEmpty())
        val keyValues = SyncJournal.keyValues(item.rowKey)
        require(keyValues.size == keys.size)
        val where = keys.joinToString(" AND ") { "`$it`=?" }
        val before = event.optJSONObject("before")
        val after = event.optJSONObject("after")
        val changed = event.optJSONArray("changed_columns") ?: JSONArray()
        val changedColumns = buildList {
            for (i in 0 until changed.length()) add(changed.getString(i))
        }

        when (item.operation.uppercase()) {
            "INSERT" -> {
                val current = readRow(db, table, where, keyValues)
                    ?: error("Cannot revert insert: current row is missing")
                require(matches(context, item, after, current, changedColumns)) {
                    "Cannot revert insert: row changed later"
                }
                if (table in setOf("finance_transactions", "places", "contacts")) {
                    val primaryReference = HubActivityUndoEngine.hasForeignKeyReference(db, table, keys.single(), keyValues.single())
                    val peoplePublicReference = table == "contacts" &&
                        HubActivityUndoEngine.hasForeignKeyReference(db, table, "public_id", current.getValue("public_id"))
                    require(!primaryReference && !peoplePublicReference) {
                        "Cannot revert insert: undo would affect a dependent row outside the applied inverse"
                    }
                }
                require(db.delete(table, where, keyValues) == 1)
            }
            "DELETE" -> {
                require(readRow(db, table, where, keyValues) == null) {
                    "Cannot restore delete: primary key is already in use"
                }
                val source = requireNotNull(before) { "Deleted row payload is missing" }
                val values = contentValues(context, item, source)
                require(db.insert(table, SQLiteDatabase.CONFLICT_ABORT, values) != -1L)
            }
            "UPDATE" -> {
                val current = readRow(db, table, where, keyValues)
                    ?: error("Cannot revert update: current row is missing")
                require(matches(context, item, after, current, changedColumns)) {
                    "Cannot revert update: changed fields were edited later"
                }
                val source = requireNotNull(before) { "Previous row payload is missing" }
                val values = ContentValues()
                changedColumns.forEach { column ->
                    putResolved(context, item, values, column, source.get(column))
                }
                require(db.update(table, SQLiteDatabase.CONFLICT_ABORT, values, where, keyValues) == 1)
            }
            else -> error("Unsupported history operation")
        }
        if (table == "since_when_counters" &&
            (!item.operation.equals("UPDATE", ignoreCase = true) ||
                changedColumns.any { it == "initial_timestamp" || it == "end_timestamp" })
        ) {
            require(!db.query(
                "SELECT 1 FROM since_when_counters WHERE $where AND end_timestamp<=initial_timestamp",
                keyValues,
            ).use { it.moveToFirst() }) { "Cannot revert counter: end must be after start" }
        }
    }

    private fun readRow(
        db: SupportSQLiteDatabase,
        table: String,
        where: String,
        args: Array<Any?>,
    ): Map<String, Any?>? =
        db.query("SELECT * FROM `$table` WHERE $where LIMIT 2", args).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val row = buildMap<String, Any?> {
                for (i in 0 until cursor.columnCount) put(cursor.getColumnName(i), cursorValue(cursor, i))
            }
            require(!cursor.moveToNext()) { "Primary key is not unique" }
            row
        }

    private fun matches(
        context: Context,
        item: GitHistoryItem,
        expected: JSONObject?,
        current: Map<String, Any?>,
        columns: List<String>,
    ): Boolean {
        if (expected == null) return false
        return columns.all { column ->
            rawEquals(resolveHistoryValue(context, item, expected.get(column)), current[column])
        }
    }

    private fun contentValues(
        context: Context,
        item: GitHistoryItem,
        source: JSONObject,
    ): ContentValues =        ContentValues().also { values ->
            source.keys().forEach { column ->
                putResolved(context, item, values, column, source.get(column))
            }
        }

    private fun putResolved(
        context: Context,
        item: GitHistoryItem,
        values: ContentValues,
        column: String,
        encoded: Any?,
    ) {
        val value = resolveHistoryValue(context, item, encoded)
        when (value) {
            null, JSONObject.NULL -> values.putNull(column)
            is ByteArray -> values.put(column, value)
            is String -> values.put(column, value)
            is Long -> values.put(column, value)
            is Int -> values.put(column, value)
            is Double -> values.put(column, value)
            is Float -> values.put(column, value)
            is Number -> values.put(column, value.toString())
            else -> error("Unsupported historical value")
        }
    }

    private fun resolveHistoryValue(
        context: Context,
        item: GitHistoryItem,
        encoded: Any?,
    ): Any? {
        if (encoded == null || encoded === JSONObject.NULL) return null
        if (encoded is JSONObject && encoded.has("\$object")) {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            return ArchivedHistoryStore.objectBytes(db, encoded.getString("\$object"))
                ?: error("Historical file has not been preserved locally")
        }
        return GitDataFormat.decodeJsonValue(encoded)
    }

    private fun cursorValue(cursor: Cursor, index: Int): Any? =
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> null
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
            Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
            else -> error("Unsupported SQLite value")
        }

    private fun rawEquals(left: Any?, right: Any?): Boolean {
        if (left is ByteArray && right is ByteArray) return left.contentEquals(right)
        if (left is Number && right is Number) return left.toString().toBigDecimal()
            .compareTo(right.toString().toBigDecimal()) == 0
        return left == right
    }

}
