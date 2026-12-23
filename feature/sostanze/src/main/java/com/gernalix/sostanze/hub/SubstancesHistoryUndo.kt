package com.gernalix.sostanze.hub

import android.database.sqlite.SQLiteConstraintException
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.CancellationException
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryChange
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.IntakeEditOutcome
import java.util.UUID

/** Compensate complete intake actions through their owner, never an old stock snapshot. */
object SubstancesHistoryUndo {
    fun available(db: SupportSQLiteDatabase, transaction: String): Boolean {
        val events = MutationEventStore.byTransaction(db, transaction)
        if (events.any { it.eventType == "substances.intake.deleted" }) return SubstancesDeletionUndo.available(db, transaction, events)
        val editing = events.any { it.eventType == "substances.intake.updated" }
        val intakeEvent = if (editing) "substances.intake.updated" else "substances.intake.created"
        if (events.none { it.eventType == intakeEvent } || events.any {
                it.actorType != "user" || it.actorSource in setOf("hub_undo", "history_revert", "history_bulk_revert") ||
                    it.eventType !in (if (editing) setOf(intakeEvent, "substances.substance.updated")
                    else setOf(intakeEvent, "substances.substance.updated", "substances.prescription.updated"))
            }) return false
        val rows = LocalHistoryStore.byTransaction(db, transaction)
        return rows.any { it.table == "intake_events" && it.operation == if (editing) "UPDATE" else "INSERT" } && rows.all { row ->
            row.actor == "user" && row.revertedBy == null && when (row.table) {
                "intake_events" -> if (editing) row.operation == "UPDATE" && row.beforeKey == row.afterKey &&
                    row.columns.isNotEmpty() && !("dose" in row.columns && "quantity" in row.columns) &&
                    setOf("timestamp_ms", "timestamp_utc", "dose", "quantity", "applied_stock_delta").containsAll(row.columns)
                    else row.operation == "INSERT" || (row.operation == "UPDATE" && row.columns.toSet() == setOf("canonical_id"))
                "stock_adjustments" -> row.operation == "INSERT"
                "substances" -> row.operation == "UPDATE" && row.columns.toSet() == setOf("stock_current")
                "prescriptions" -> !editing && row.operation == "UPDATE" && row.columns.toSet() == setOf("remaining_doses")
                else -> false
            }
        }
    }

    suspend fun undo(database: PersonalHubDatabase, transaction: String): Boolean = try { database.withTransaction {
        val db = database.openHelper.writableDatabase
        if (!available(db, transaction)) return@withTransaction false
        if (MutationEventStore.byTransaction(db, transaction).any { it.eventType == "substances.intake.deleted" })
            return@withTransaction SubstancesDeletionUndo.undo(database, transaction)
        val rows = LocalHistoryStore.byTransaction(db, transaction)
        val editing = rows.none { it.table == "intake_events" && it.operation == "INSERT" }
        val edits = if (editing) editedIntakes(database, rows) ?: return@withTransaction false else emptyList()
        val snapshots = if (editing) emptyList() else recordedIntakes(db, transaction, rows) ?: return@withTransaction false
        if (editing) { if (!balancedEditEffects(db, rows, edits)) return@withTransaction false }
        else if (!balancedEffects(db, rows, snapshots)) return@withTransaction false
        // New links are a later user intention. Never delete their target underneath them.
        if (snapshots.any { intake -> db.query("SELECT 1 FROM hub_entity_bindings WHERE module_id='substances' AND entity_kind='intake' AND canonical_id=? LIMIT 1",
                arrayOf(intake.canonicalId)).use { it.moveToFirst() } }) return@withTransaction false
        val previous = db.query("SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use { c ->
            if (!c.moveToFirst()) null else Array<Any?>(4) { if (c.isNull(it)) null else c.getString(it) }
        }
        val compensation = "undo:" + UUID.randomUUID()
        GitDataTracking.setEditContext(db, "user", "hub_undo", "Undo recorded intake group", compensation)
        try {
            val owner = SostanzeRepository(database)
            if (editing) {
                for (edit in edits) check(owner.restoreIntakeEdit(edit.current, edit.previous) == IntakeEditOutcome.Updated)
            } else if (!owner.undoIntakesIfUnchanged(snapshots)) return@withTransaction false
            db.execSQL("UPDATE ${LocalHistoryStore.TABLE} SET reverted_by=? WHERE transaction_id=? AND reverted_by IS NULL",
                arrayOf(compensation, transaction))
            db.execSQL("UPDATE hub_activity_log SET status='REVERTED',reverted_at=? WHERE group_id=? AND status='ACTIVE'",
                arrayOf<Any>(System.currentTimeMillis(), transaction))
            true
        } finally {
            GitDataTracking.clearEditContext(db)
            if (previous != null) db.execSQL("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,?,?,?,?)", previous)
        }
    } } catch (error: CancellationException) { throw error }
    catch (_: SQLiteConstraintException) { false }
    catch (_: IllegalArgumentException) { false }
    catch (_: IllegalStateException) { false }
    catch (_: CharacterCodingException) { false }

    private data class Edit(val current: IntakeEventEntity, val previous: IntakeEventEntity)

    private suspend fun editedIntakes(database: PersonalHubDatabase, rows: List<LocalHistoryChange>): List<Edit>? {
        val db = database.openHelper.writableDatabase
        val edits = mutableListOf<Edit>()
        for (row in rows.filter { it.table == "intake_events" }) {
            val id = row.afterKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Number ?: return null
            if (edits.any { it.current.id == id.toLong() }) return null
            val current = database.dao().intakeById(id.toLong()) ?: return null
            // An old edit must not overwrite any later version, even if values coincidentally match.
            if (db.query("SELECT 1 FROM hub_local_changes WHERE table_name='intake_events' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
                    arrayOf<Any?>(row.sequence, row.beforeKey, row.afterKey)).use { it.moveToFirst() }) return null
            val before = LocalHistoryStore.payload(db, row, true) ?: return null
            val after = LocalHistoryStore.payload(db, row, false) ?: return null
            val values = mapOf("timestamp_ms" to current.timestampMs, "timestamp_utc" to current.timestampUtc,
                "dose" to current.dose, "quantity" to current.quantity, "applied_stock_delta" to current.appliedStockDelta)
            if (before.keys != row.columns.toSet() || after.keys != before.keys || after.any { (key, value) -> values[key] != value }) return null
            if (before.values.any { it !is Number } || before.any { (key, value) -> key.startsWith("timestamp_") && value !is Long }) return null
            val previous = current.copy(timestampMs = (before["timestamp_ms"] as? Number)?.toLong() ?: current.timestampMs,
                timestampUtc = (before["timestamp_utc"] as? Number)?.toLong() ?: current.timestampUtc,
                dose = (before["dose"] as? Number)?.toDouble() ?: current.dose,
                quantity = (before["quantity"] as? Number)?.toDouble() ?: current.quantity,
                appliedStockDelta = (before["applied_stock_delta"] as? Number)?.toDouble() ?: current.appliedStockDelta)
            if (previous.dose == current.dose && previous.quantity == current.quantity &&
                previous.appliedStockDelta != current.appliedStockDelta) return null
            edits += Edit(current, previous)
        }
        return edits.takeIf { it.isNotEmpty() }
    }

    private fun balancedEditEffects(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>, edits: List<Edit>): Boolean {
        val stock = mutableMapOf<Long, Double>()
        val actual = mutableListOf<Triple<String, Long, Double>>()
        for (row in rows) when (row.table) {
            "substances" -> {
                val id = row.afterKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Number ?: return false
                val before = LocalHistoryStore.payload(db, row, true)?.get("stock_current") as? Number ?: return false
                val after = LocalHistoryStore.payload(db, row, false)?.get("stock_current") as? Number ?: return false
                stock[id.toLong()] = stock.getOrDefault(id.toLong(), 0.0) + (after.toDouble() - before.toDouble())
            }
            "stock_adjustments" -> {
                val value = LocalHistoryStore.payload(db, row, false) ?: return false
                val note = value["note"] as? String ?: return false
                val delta = value["delta"] as? Number ?: return false
                val parent = (value["substance_id"] as? Number)?.toLong() ?: return false
                actual += Triple(note, parent, delta.toDouble())
            }
        }
        val expected = edits.filter { it.current.appliedStockDelta != it.previous.appliedStockDelta }
            .map { Triple("edit intake:${it.current.id}", it.current.substanceId, it.current.appliedStockDelta - it.previous.appliedStockDelta) }.toMutableList()
        for (adjustment in actual) if (!expected.remove(adjustment)) return false
        if (expected.isNotEmpty()) return false
        val deltas = edits.groupBy { it.current.substanceId }.mapValues { (_, group) ->
            group.sumOf { it.current.appliedStockDelta - it.previous.appliedStockDelta }
        }
        return (stock.keys + deltas.keys).all { id ->
            val a = stock.getOrDefault(id, 0.0); val b = deltas.getOrDefault(id, 0.0)
            a.isFinite() && b.isFinite() && kotlin.math.abs(a - b) <= 4 * Math.ulp(maxOf(kotlin.math.abs(a), kotlin.math.abs(b)))
        }
    }

    private fun recordedIntakes(db: SupportSQLiteDatabase, transaction: String, rows: List<LocalHistoryChange>): List<IntakeEventEntity>? {
        val events = MutationEventStore.byTransaction(db, transaction).filter { it.eventType == "substances.intake.created" }
        val inserts = rows.filter { it.table == "intake_events" && it.operation == "INSERT" }
        val result = mutableListOf<IntakeEventEntity>()
        for (row in inserts) {
            val payload = LocalHistoryStore.payload(db, row, false) ?: return null
            fun number(key: String) = payload[key] as? Number
            val id = number("id")?.toLong() ?: return null
            val event = events.singleOrNull { it.entityId == id.toString() } ?: return null
            val canonical = event.canonicalId?.takeIf(String::isNotBlank) ?: return null
            val storedCanonical = payload["canonical_id"] as? String ?: return null
            if (storedCanonical.isNotBlank() && storedCanonical != canonical) return null
            // Canonical repair can be captured before the birth INSERT; keep the semantic ID.
            result += snapshot(payload, canonical) ?: return null
        }
        if (result.size != events.size || result.map { it.id }.distinct().size != result.size) return null
        val identities = result.associate { it.id to it.canonicalId }
        for (row in rows.filter { it.table == "intake_events" && it.operation == "UPDATE" }) {
            val id = row.afterKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Number ?: return null
            if (LocalHistoryStore.payload(db, row, false)?.get("canonical_id") != identities[id.toLong()]) return null
        }
        return result
    }

    internal fun snapshot(payload: Map<String, Any?>, canonical: String): IntakeEventEntity? {
        val fields = setOf("id", "substance_id", "timestamp_ms", "timestamp_utc", "dose", "dose_unit", "tap_group_id", "quantity", "applied_stock_delta", "prescription_id", "canonical_id")
        if (payload.keys != fields || canonical.isBlank()) return null
        if (payload["tap_group_id"] != null && payload["tap_group_id"] !is String) return null
        if (payload["prescription_id"] != null && payload["prescription_id"] !is Long) return null
        val stored = payload["canonical_id"] as? String ?: return null
        if (stored.isNotBlank() && stored != canonical) return null
        return IntakeEventEntity(id = payload["id"] as? Long ?: return null,
            substanceId = payload["substance_id"] as? Long ?: return null,
            timestampMs = payload["timestamp_ms"] as? Long ?: return null,
            timestampUtc = payload["timestamp_utc"] as? Long ?: return null,
            dose = (payload["dose"] as? Number)?.toDouble() ?: return null,
            doseUnit = payload["dose_unit"] as? String ?: return null,
            tapGroupId = payload["tap_group_id"] as? String,
            quantity = (payload["quantity"] as? Number)?.toDouble() ?: return null,
            appliedStockDelta = (payload["applied_stock_delta"] as? Number)?.toDouble() ?: return null,
            prescriptionId = payload["prescription_id"] as? Long, canonicalId = canonical)
    }

    private fun balancedEffects(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>, intakes: List<IntakeEventEntity>): Boolean {
        fun payload(row: LocalHistoryChange, before: Boolean) = LocalHistoryStore.payload(db, row, before).orEmpty()
        val stock = mutableMapOf<Long, Double>()
        val prescriptions = mutableMapOf<Long, Long>()
        val adjustments = mutableListOf<Triple<Long, Long, Double>>()
        for (row in rows) when (row.table) {
            "substances", "prescriptions" -> {
                val key = row.afterKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Number ?: return false
                val field = if (row.table == "substances") "stock_current" else "remaining_doses"
                val before = payload(row, true)[field] as? Number ?: return false
                val after = payload(row, false)[field] as? Number ?: return false
                if (row.table == "substances") stock[key.toLong()] = stock.getOrDefault(key.toLong(), 0.0) + (after.toDouble() - before.toDouble())
                else prescriptions[key.toLong()] = prescriptions.getOrDefault(key.toLong(), 0L) + after.toLong() - before.toLong()
            }
            "stock_adjustments" -> {
                val value = payload(row, false)
                if (value["note"] != "intake") return false
                adjustments += Triple((value["substance_id"] as? Number)?.toLong() ?: return false,
                    (value["timestamp_ms"] as? Number)?.toLong() ?: return false,
                    (value["delta"] as? Number)?.toDouble() ?: return false)
            }
        }
        val expectedStock = intakes.groupBy { it.substanceId }.mapValues { (_, values) -> values.sumOf { it.appliedStockDelta } }
        if ((stock.keys + expectedStock.keys).any { id -> stock.getOrDefault(id, 0.0) != expectedStock.getOrDefault(id, 0.0) }) return false
        val expectedPrescriptions = intakes.mapNotNull { it.prescriptionId }.groupingBy { it }.eachCount().mapValues { -it.value.toLong() }
        if (prescriptions != expectedPrescriptions) return false
        val expectedAdjustments = intakes.map { Triple(it.substanceId, it.timestampMs, it.appliedStockDelta) }.toMutableList()
        for (adjustment in adjustments) if (!expectedAdjustments.remove(adjustment)) return false
        return expectedAdjustments.isEmpty()
    }
}
