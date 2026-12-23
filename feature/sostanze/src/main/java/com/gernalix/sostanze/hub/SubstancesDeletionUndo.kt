package com.gernalix.sostanze.hub

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEvent
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.SostanzeRepository
import java.util.UUID

/** Explicit deletion has its own provenance; legacy Undo/delete ambiguity is not guessed. */
internal object SubstancesDeletionUndo {
    fun available(db: SupportSQLiteDatabase, transaction: String, events: List<MutationEvent>): Boolean {
        if (events.none { it.eventType == "substances.intake.deleted" } || events.any {
                it.actorType != "user" || it.actorSource != "intake_delete" ||
                    it.eventType !in setOf("substances.intake.deleted", "substances.substance.updated", "substances.prescription.updated")
            }) return false
        val rows = LocalHistoryStore.byTransaction(db, transaction)
        return rows.isNotEmpty() && rows.all { row -> row.actor == "user" && row.source == "intake_delete" && row.revertedBy == null && when (row.table) {
            "intake_events" -> row.operation == "DELETE"
            "stock_adjustments" -> row.operation == "INSERT"
            "substances" -> row.operation == "UPDATE" && row.columns.toSet() == setOf("stock_current")
            "prescriptions" -> row.operation == "UPDATE" && row.columns.toSet() == setOf("remaining_doses")
            else -> false
        } }
    }

    suspend fun undo(database: PersonalHubDatabase, transaction: String): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        val events = MutationEventStore.byTransaction(db, transaction)
        if (!available(db, transaction, events)) return@withTransaction false
        val rows = LocalHistoryStore.byTransaction(db, transaction)
        val originals = mutableListOf<IntakeEventEntity>()
        for (row in rows.filter { it.table == "intake_events" }) {
            val payload = LocalHistoryStore.payload(db, row, true) ?: return@withTransaction false
            val id = payload["id"] as? Long ?: return@withTransaction false
            val event = events.singleOrNull { it.eventType == "substances.intake.deleted" && it.entityId == id.toString() }
                ?: return@withTransaction false
            if (row.beforeKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() != id || payload["canonical_id"] != event.canonicalId) return@withTransaction false
            val original = SubstancesHistoryUndo.snapshot(payload, event.canonicalId ?: return@withTransaction false)
                ?: return@withTransaction false
            if (db.query("SELECT 1 FROM hub_local_changes WHERE table_name='intake_events' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
                    arrayOf<Any?>(row.sequence, row.beforeKey, row.afterKey)).use { it.moveToFirst() }) return@withTransaction false
            originals += original
        }
        if (originals.isEmpty() || originals.size != events.count { it.eventType == "substances.intake.deleted" }) return@withTransaction false
        val stock = mutableMapOf<Long, Double>()
        val refunds = mutableMapOf<Long, Int>()
        val ledger = mutableListOf<Pair<Long, Double>>()
        for (row in rows) when (row.table) {
            "substances", "prescriptions" -> {
                val key = row.afterKey?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Long ?: return@withTransaction false
                val field = if (row.table == "substances") "stock_current" else "remaining_doses"
                val before = LocalHistoryStore.payload(db, row, true)?.get(field) as? Number ?: return@withTransaction false
                val after = LocalHistoryStore.payload(db, row, false)?.get(field) as? Number ?: return@withTransaction false
                if (row.table == "substances") stock[key] = stock.getOrDefault(key, 0.0) + (after.toDouble() - before.toDouble())
                else {
                    val delta = after.toLong() - before.toLong()
                    if (delta !in 0L..originals.count { it.prescriptionId == key }.toLong()) return@withTransaction false
                    val total = refunds.getOrDefault(key, 0).toLong() + delta
                    if (total > originals.count { it.prescriptionId == key }) return@withTransaction false
                    refunds[key] = total.toInt()
                }
            }
            "stock_adjustments" -> {
                val value = LocalHistoryStore.payload(db, row, false) ?: return@withTransaction false
                if (value["note"] != "delete intake") return@withTransaction false
                ledger += (value["substance_id"] as? Long ?: return@withTransaction false) to
                    ((value["delta"] as? Number)?.toDouble() ?: return@withTransaction false)
            }
        }
        val expectedLedger = originals.map { it.substanceId to -it.appliedStockDelta }.toMutableList()
        for (entry in ledger) if (!expectedLedger.remove(entry)) return@withTransaction false
        if (expectedLedger.isNotEmpty()) return@withTransaction false
        val expectedStock = originals.groupBy { it.substanceId }.mapValues { (_, values) -> -values.sumOf { it.appliedStockDelta } }
        if ((stock.keys + expectedStock.keys).any { key ->
                val a = stock.getOrDefault(key, 0.0); val b = expectedStock.getOrDefault(key, 0.0)
                !a.isFinite() || !b.isFinite() || kotlin.math.abs(a - b) > 4 * Math.ulp(maxOf(kotlin.math.abs(a), kotlin.math.abs(b)))
            }) return@withTransaction false
        val previous = db.query("SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use { c ->
            if (!c.moveToFirst()) null else Array<Any?>(4) { if (c.isNull(it)) null else c.getString(it) }
        }
        val compensation = "undo:" + UUID.randomUUID()
        GitDataTracking.setEditContext(db, "user", "hub_undo", "Restore deleted intake group", compensation)
        try {
            if (!SostanzeRepository(database).restoreDeletedIntakes(originals, refunds)) return@withTransaction false
            db.execSQL("UPDATE hub_local_changes SET reverted_by=? WHERE transaction_id=? AND reverted_by IS NULL", arrayOf(compensation, transaction))
            db.execSQL("UPDATE hub_activity_log SET status='REVERTED',reverted_at=? WHERE group_id=? AND status='ACTIVE'",
                arrayOf<Any>(System.currentTimeMillis(), transaction))
            true
        } finally {
            GitDataTracking.clearEditContext(db)
            if (previous != null) db.execSQL("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,?,?,?,?)", previous)
        }
    }
}
