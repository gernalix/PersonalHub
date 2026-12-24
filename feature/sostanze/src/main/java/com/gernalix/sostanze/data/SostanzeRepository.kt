package com.gernalix.sostanze.data

import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine

import androidx.room.withTransaction
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.sostanze.domain.InteractionEnforcementMode
import com.gernalix.sostanze.domain.InteractionRulePlan
import com.gernalix.sostanze.domain.IntakeRecord
import com.gernalix.sostanze.domain.SostanzeEngine
import com.gernalix.sostanze.domain.SubstancePlan
import com.gernalix.sostanze.domain.startOfDayMs
import com.gernalix.sostanze.domain.toLocalDate
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

data class SostanzeSnapshot(
    val substances: List<SubstanceEntity> = emptyList(),
    val stockAdjustments: List<StockAdjustmentEntity> = emptyList(),
    val prescriptions: List<PrescriptionEntity> = emptyList(),
    val prescriptionDetails: List<PrescriptionDetail> = emptyList(),
    val interactionRules: List<InteractionRuleEntity> = emptyList(),
    val interactionTargets: List<InteractionTargetEntity> = emptyList(),
    val notifications: List<NotificationStateEntity> = emptyList(),
    val macros: List<MacroEntity> = emptyList(),
    val macroItems: List<MacroItemEntity> = emptyList(),
)

class SostanzeRepository(private val db: PersonalHubDatabase) {
    private val dao = db.dao()
    private val sharedTags = SharedTagEngine(db)
    val tags = sharedTags.observe(HubTagNamespaces.SUBSTANCES)
    val tagAssignments = sharedTags.observeAssignments(HubTagNamespaces.SUBSTANCES)
    // Recompute dose state even when a widget tap leaves stock at zero.
    private val intakeChanges = db.invalidationTracker.createFlow("intake_events")

    val homeSnapshot: Flow<SostanzeSnapshot> = combine(
        dao.observeSubstances(),
        intakeChanges,
        dao.observeInteractionRules(),
        dao.observeInteractionTargets(),
        dao.observeMacros(),
        dao.observeMacroItems(),
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        SostanzeSnapshot(
            substances = values[0] as List<SubstanceEntity>,
            interactionRules = values[2] as List<InteractionRuleEntity>,
            interactionTargets = values[3] as List<InteractionTargetEntity>,
            macros = values[4] as List<MacroEntity>,
            macroItems = values[5] as List<MacroItemEntity>,
        )
    }

    val snapshot: Flow<SostanzeSnapshot> = combine(
        dao.observeSubstances(),
        intakeChanges,
        dao.observeStockAdjustments(),
        dao.observePrescriptionDetails(),
        dao.observeInteractionRules(),
        dao.observeInteractionTargets(),
        dao.observeNotificationState(),
        dao.observeMacros(),
        dao.observeMacroItems(),
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        SostanzeSnapshot(
            substances = values[0] as List<SubstanceEntity>,
            stockAdjustments = values[2] as List<StockAdjustmentEntity>,
            prescriptionDetails = values[3] as List<PrescriptionDetail>,
            prescriptions = (values[3] as List<PrescriptionDetail>).map { it.prescription },
            interactionRules = values[4] as List<InteractionRuleEntity>,
            interactionTargets = values[5] as List<InteractionTargetEntity>,
            notifications = values[6] as List<NotificationStateEntity>,
            macros = values[7] as List<MacroEntity>,
            macroItems = values[8] as List<MacroItemEntity>,
        )
    }

    /** Production databases intentionally start empty. Demo/personal rows are never seeded. */
    suspend fun initialize() = Unit

    suspend fun substanceById(substanceId: Long): SubstanceEntity? = dao.substanceById(substanceId)

    internal suspend fun recordWidgetIntake(substanceId: Long, tapId: String): IntakeOutcome {
        // A caller-owned transaction could roll back after the widget reported success.
        check(!db.openHelper.writableDatabase.inTransaction()) { "The widget must own the intake commit" }
        return db.withTransaction {
            val result = recordIntake(substanceId, idempotencyKey = tapId)
            if (result is IntakeOutcome.Recorded) {
                // Roll back the dose, prescription and stock together if History missed the write.
                checkNotNull(widgetIntakeTitle(result.id, substanceId, tapId))
            }
            result
        }
    }

    /** Match this tap in the substance's own list and in the journal used by History. */
    internal fun widgetIntakeTitle(id: Long, substanceId: Long, tapId: String): String? =
        db.openHelper.readableDatabase.query(
            """SELECT s.name FROM intake_events i
                JOIN substances s ON s.id = i.substance_id
                JOIN mutation_events m ON m.entity_type = 'intake' AND m.entity_id = CAST(i.id AS TEXT)
                    AND m.entity_kind = 'substances/intake' AND m.canonical_id = i.canonical_id
                WHERE i.id = ? AND i.substance_id = ? AND i.tap_group_id = ? AND i.canonical_id <> ''
                    AND m.module = 'substances' AND m.event_type = 'substances.intake.created'
                LIMIT 2""",
            arrayOf<Any>(id, substanceId, tapId),
        ).use { cursor ->
            if (cursor.count == 1 && cursor.moveToFirst()) cursor.getString(0) else null
        }

    internal suspend fun intakesForDoseState(timestampMs: Long, zone: ZoneId, lookbackMs: Long): List<IntakeRecord> {
        val date = timestampMs.toLocalDate(zone)
        val interactionStart = if (timestampMs < Long.MIN_VALUE + lookbackMs) Long.MIN_VALUE else timestampMs - lookbackMs
        return dao.intakesInDoseWindow(
            minOf(date.startOfDayMs(zone), interactionStart),
            date.plusDays(1).startOfDayMs(zone),
        ).map { it.toRecord() }
    }

    suspend fun tagsForSubstance(substanceId: Long) =
        sharedTags.tags(HubEntityRef("substances", "substance", substanceId.toString()))

    suspend fun setSubstanceTags(substanceId: Long, names: Collection<String>) =
        sharedTags.replaceByNames(
            HubEntityRef("substances", "substance", substanceId.toString()),
            HubTagNamespaces.SUBSTANCES,
            names,
        )

    suspend fun saveSubstance(
        substance: SubstanceEntity,
        tagNames: Collection<String>? = null,
        preserveCurrentStock: Boolean = false,
    ): SubstanceSaveOutcome = db.withTransaction {
        val current = if (substance.id == 0L) null else {
            dao.substanceById(substance.id) ?: return@withTransaction SubstanceSaveOutcome.Missing
        }
        persistSubstance(substance, tagNames, preserveCurrentStock, current)
    }

    internal suspend fun editSubstanceIfUnchanged(
        original: SubstanceEntity,
        edited: SubstanceEntity,
        tagEdit: SubstanceTagEdit?,
        preserveCurrentStock: Boolean,
    ): SubstanceSaveOutcome = db.withTransaction {
        if (original.id == 0L || original.id != edited.id || original.canonicalId != edited.canonicalId) {
            return@withTransaction SubstanceSaveOutcome.Changed
        }
        val current = dao.substanceById(original.id) ?: return@withTransaction SubstanceSaveOutcome.Missing
        val comparable = if (preserveCurrentStock) current.copy(stockCurrent = original.stockCurrent) else current
        if (comparable != original) return@withTransaction SubstanceSaveOutcome.Changed

        if (tagEdit != null) {
            val currentTags = tagsForSubstance(original.id)
                .filter { it.namespace == HubTagNamespaces.SUBSTANCES }
                .associate { it.id to it.name }
            if (currentTags != tagEdit.originalNames) return@withTransaction SubstanceSaveOutcome.Changed
        }
        persistSubstance(edited, tagEdit?.names, preserveCurrentStock, current)
    }

    private suspend fun persistSubstance(
        substance: SubstanceEntity,
        tagNames: Collection<String>?,
        preserveCurrentStock: Boolean,
        current: SubstanceEntity?,
    ): SubstanceSaveOutcome {
        val canonical = canonicalName(substance.name)
        if (canonical.isEmpty()) return SubstanceSaveOutcome.Invalid("name")
        val matches = dao.substancesByCanonicalName(canonical).filter { it.id != substance.id }
        matches.firstOrNull { it.archived }?.let { return SubstanceSaveOutcome.RestoreRequired(it.id) }
        if (matches.isNotEmpty()) return SubstanceSaveOutcome.Duplicate(matches.first().id)
        val normalized = substance.copy(name = substance.name.trim(), canonicalName = canonical).validatedUnits()
        val id = if (current == null) {
            dao.insertSubstance(normalized)
        } else {
            val updated = if (preserveCurrentStock) {
                normalized.copy(stockCurrent = current.stockCurrent, stockUnit = current.stockUnit)
            } else normalized
            if (updated != current) dao.updateSubstance(updated)
            if (updated.stockUnit.equals(current.stockUnit, ignoreCase = true) &&
                updated.stockCurrent != current.stockCurrent
            ) {
                recordStockAdjustment(current, updated.stockCurrent, "edit stock")
            }
            normalized.id
        }
        if (tagNames != null) setSubstanceTags(id, tagNames)
        return SubstanceSaveOutcome.Saved(id)
    }

    suspend fun recordIntake(
        substanceId: Long,
        timestampMs: Long = System.currentTimeMillis(),
        idempotencyKey: String = UUID.randomUUID().toString(),
        allowWarning: Boolean = true,
        quantity: Double = 1.0,
        unit: String? = null,
    ): IntakeOutcome = recordIntakeValues(substanceId, timestampMs, idempotencyKey, allowWarning, quantity, unit, null)

    /** One tap with an explicit dose still counts as exactly one intake. */
    internal suspend fun recordChosenDose(
        substanceId: Long,
        amount: Double,
        unit: String,
        idempotencyKey: String,
        timestampMs: Long = System.currentTimeMillis(),
    ): IntakeOutcome = recordIntakeValues(substanceId, timestampMs, idempotencyKey, true, 1.0, unit, amount)

    private suspend fun recordIntakeValues(
        substanceId: Long,
        timestampMs: Long,
        idempotencyKey: String,
        allowWarning: Boolean,
        quantity: Double,
        unit: String?,
        chosenDose: Double?,
    ): IntakeOutcome = db.withTransaction {
            val substance = dao.substanceById(substanceId) ?: return@withTransaction IntakeOutcome.NotFound
            if (substance.archived) return@withTransaction IntakeOutcome.Archived
            if (dao.intakeCountForKey(idempotencyKey) > 0) return@withTransaction IntakeOutcome.Duplicate
            if (!quantity.isFinite() || quantity <= 0.0) return@withTransaction IntakeOutcome.InvalidQuantity
            val requestedUnit = unit ?: substance.doseUnit
            if (!substance.stockUnit.equals(substance.doseUnit, ignoreCase = true) || !requestedUnit.equals(substance.doseUnit, ignoreCase = true)) return@withTransaction IntakeOutcome.UnsupportedUnits
            val dose = chosenDose ?: substance.dosePerIntake
            val appliedDose = intakeAmount(dose, quantity)
            if (!appliedDose.isFinite() || appliedDose <= 0.0) return@withTransaction IntakeOutcome.InvalidQuantity
            val plans = dao.allSubstances().map { it.toPlan() }
            val targetsByRule = dao.allInteractionTargets().groupBy { it.ruleId }
            val rules = dao.allInteractionRules().map { it.toPlan(targetsByRule[it.id].orEmpty()) }
            val zone = ZoneId.systemDefault()
            val intakes = intakesForDoseState(timestampMs, zone, SostanzeEngine.interactionLookbackMs(rules, substanceId))
            val state = SostanzeEngine.doseState(substance.toPlan(), intakes, rules, plans, timestampMs, zone)
            val block = state.block
            if (block != null && !block.warningOnly) return@withTransaction IntakeOutcome.Blocked(block.sourceName, block.untilMs)
            if (block?.warningOnly == true && !allowWarning) return@withTransaction IntakeOutcome.Warning(block.sourceName, block.untilMs)
            if (state.nextIdealMs != null && timestampMs < state.nextIdealMs && !substance.prn) {
                return@withTransaction IntakeOutcome.Early(state.nextIdealMs)
            }
            if (state.dosesPlannedToday > 0 && state.dosesDoneToday >= state.dosesPlannedToday) return@withTransaction IntakeOutcome.Duplicate
            val prescription = dao.currentPrescription(substanceId)
            val newStock = (substance.stockCurrent - appliedDose).coerceAtLeast(0.0)
            val appliedStockDelta = newStock - substance.stockCurrent
            val eventId = dao.insertIntake(
                IntakeEventEntity(
                    substanceId = substanceId,
                    timestampMs = timestampMs,
                    timestampUtc = timestampMs,
                    dose = dose,
                    doseUnit = substance.doseUnit,
                    tapGroupId = idempotencyKey,
                    quantity = quantity,
                    appliedStockDelta = appliedStockDelta,
                    prescriptionId = prescription?.id,
                )
            )
            check(eventId > 0) { "The intake was not saved" }
            dao.updateStock(substanceId, newStock)
            dao.insertStockAdjustment(
                StockAdjustmentEntity(
                    substanceId = substanceId,
                    timestampMs = timestampMs,
                    timestampUtc = timestampMs,
                    delta = appliedStockDelta,
                    note = "intake",
                    resultingStock = newStock,
                )
            )
            prescription?.let { dao.updatePrescriptionRemaining(it.id, it.remainingDoses - 1) }
            IntakeOutcome.Recorded(eventId, block?.takeIf { it.warningOnly }?.sourceName)
    }

    suspend fun recordMacro(macroId: Long, timestampMs: Long = System.currentTimeMillis()): List<IntakeOutcome> = db.withTransaction {
        val groupId = UUID.randomUUID().toString()
        dao.macroItems(macroId).mapIndexed { index, item ->
            recordIntake(item.substanceId, timestampMs, "$groupId:$index")
        }
    }

    suspend fun undoLastIntake(substanceId: Long): Boolean = db.withTransaction {
        val intake = dao.lastIntakeFor(substanceId) ?: return@withTransaction false
        undoIntakes(listOf(intake.id))
    }

    suspend fun undoIntakes(ids: List<Long>): Boolean = withIntakeProvenance("hub_undo") { undoIntakesChecked(ids, null) }

    /** History Undo must refuse an edited/deleted member rather than undo a newer intention. */
    suspend fun undoIntakesIfUnchanged(expected: List<IntakeEventEntity>): Boolean =
        undoIntakesChecked(expected.map { it.id }, expected)

    private suspend fun undoIntakesChecked(ids: List<Long>, expected: List<IntakeEventEntity>?, note: String = "undo tap"): Boolean = db.withTransaction {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return@withTransaction false
        val intakes = dao.intakesByIds(distinctIds)
        if (intakes.size != distinctIds.size) return@withTransaction false
        if (expected != null && (expected.map { it.id }.distinct().size != expected.size ||
                expected.associateBy { it.id } != intakes.associateBy { it.id })) return@withTransaction false
        val substances = intakes.map { it.substanceId }.distinct().associateWith { dao.substanceById(it) }
        // Validate the complete plan before the first write. The refund applies to current stock,
        // preserving subsequent intakes/restocks; it never restores an old stock snapshot.
        if (intakes.any { intake ->
                val substance = substances[intake.substanceId]
                substance == null || !substance.stockCurrent.isFinite() || substance.stockCurrent < 0.0 ||
                    !substance.stockUnit.equals(intake.doseUnit, ignoreCase = true) ||
                    !intake.appliedStockDelta.isFinite() || intake.appliedStockDelta > 0.0
            }) return@withTransaction false
        if (intakes.groupBy { it.substanceId }.any { (id, rows) ->
                !(requireNotNull(substances[id]).stockCurrent - rows.sumOf { it.appliedStockDelta }).isFinite()
            }) return@withTransaction false
        val prescriptions = intakes.mapNotNull { it.prescriptionId }.distinct().associateWith { dao.prescriptionById(it) }
        if (expected != null && intakes.any { intake -> intake.prescriptionId?.let { id ->
                prescriptions[id]?.substanceId != intake.substanceId
            } == true }) return@withTransaction false
        for (intake in intakes) {
            val substance = requireNotNull(dao.substanceById(intake.substanceId))
            val restored = -intake.appliedStockDelta
            val newStock = substance.stockCurrent + restored
            dao.deleteIntake(intake)
            dao.updateStock(intake.substanceId, newStock)
            val now = System.currentTimeMillis()
            dao.insertStockAdjustment(StockAdjustmentEntity(substanceId = intake.substanceId,
                timestampMs = now, timestampUtc = now, delta = restored,
                note = note, resultingStock = newStock))
            intake.prescriptionId?.let { id ->
                dao.prescriptionById(id)?.let { prescription ->
                    // Restoring an intake must never decrease an already overfilled prescription.
                    if (prescription.remainingDoses < prescription.packageDoseCount)
                        dao.updatePrescriptionRemaining(id, prescription.remainingDoses + 1)
                }
            }
        }
        true
    }

    suspend fun deleteIntake(id: Long): Boolean = withIntakeProvenance("intake_delete") {
        undoIntakesChecked(listOf(id), null, note = "delete intake")
    }

    private suspend fun <T> withIntakeProvenance(source: String, block: suspend () -> T): T = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val previous = sql.query("SELECT actor,source,reason,group_id FROM hub_git_edit_context WHERE id=1").use { c ->
            if (!c.moveToFirst()) null else Array<Any?>(4) { if (c.isNull(it)) null else c.getString(it) }
        }
        GitDataTracking.setEditContext(sql, previous?.get(0) as? String ?: "user", source,
            previous?.get(2) as? String, previous?.get(3) as? String ?: "txn:" + UUID.randomUUID())
        try { block() } finally {
            GitDataTracking.clearEditContext(sql)
            if (previous != null) sql.execSQL("INSERT INTO hub_git_edit_context(id,actor,source,reason,group_id) VALUES(1,?,?,?,?)", previous)
        }
    }

    /** Restore the same deleted receipts, consuming only their historical effective stock. */
    suspend fun restoreDeletedIntakes(originals: List<IntakeEventEntity>, prescriptionRefunds: Map<Long, Int>): Boolean = db.withTransaction {
        if (originals.isEmpty() || originals.map { it.id }.distinct().size != originals.size ||
            originals.map { it.canonicalId }.distinct().size != originals.size) return@withTransaction false
        val tapKeys = originals.mapNotNull { it.tapGroupId }
        if (tapKeys.distinct().size != tapKeys.size) return@withTransaction false
        val prescriptionIds = originals.mapNotNull { it.prescriptionId }.toSet()
        if (prescriptionRefunds.any { (id, count) -> id !in prescriptionIds || count < 0 || count > originals.count { it.prescriptionId == id } }) return@withTransaction false
        for (intake in originals) {
            if (dao.intakeById(intake.id) != null || intake.canonicalId.isBlank() ||
                intake.tapGroupId?.let { dao.intakeCountForKey(it) > 0 } == true ||
                !intake.dose.isFinite() || intake.dose <= 0.0 || !intake.quantity.isFinite() || intake.quantity <= 0.0 ||
                !(intake.dose * intake.quantity).isFinite() || !intake.appliedStockDelta.isFinite() || intake.appliedStockDelta > 0.0) return@withTransaction false
            val parent = dao.substanceById(intake.substanceId) ?: return@withTransaction false
            if (!parent.stockCurrent.isFinite() || parent.stockCurrent < 0.0 ||
                !parent.stockUnit.equals(intake.doseUnit, ignoreCase = true)) return@withTransaction false
            if (intake.prescriptionId?.let { dao.prescriptionById(it)?.substanceId != intake.substanceId } == true) return@withTransaction false
            val identity = db.openHelper.readableDatabase.query("SELECT local_table,local_key,entity_kind,lifecycle FROM hub_entities WHERE canonical_id=?",
                arrayOf(intake.canonicalId)).use { c -> c.moveToFirst() && c.getString(0) == "intake_events" && c.getString(1) == intake.id.toString() &&
                    c.getString(2) == "substances/intake" && c.getString(3) == "TOMBSTONED" }
            if (!identity) return@withTransaction false
        }
        val counters = prescriptionRefunds.mapValues { (id, refund) ->
            val current = dao.prescriptionById(id) ?: return@withTransaction false
            val restored = current.remainingDoses.toLong() - refund
            if (restored !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return@withTransaction false
            restored.toInt()
        }
        for (intake in originals) {
            val parent = requireNotNull(dao.substanceById(intake.substanceId))
            val stock = (parent.stockCurrent + intake.appliedStockDelta).coerceAtLeast(0.0)
            val applied = stock - parent.stockCurrent
            dao.insertIntake(intake.copy(appliedStockDelta = applied))
            dao.updateStock(intake.substanceId, stock)
            val now = System.currentTimeMillis()
            dao.insertStockAdjustment(StockAdjustmentEntity(substanceId = intake.substanceId,
                timestampMs = now, timestampUtc = now, delta = applied, note = "undo delete intake:${intake.id}", resultingStock = stock))
        }
        counters.forEach { (id, count) -> dao.updatePrescriptionRemaining(id, count) }
        true
    }

    suspend fun editIntake(id: Long, timestampMs: Long, quantity: Double): IntakeEditOutcome =
        editIntakeValues(id, timestampMs, quantity)

    internal suspend fun editIntakeIfUnchanged(
        original: IntakeEventEntity,
        timestampMs: Long?,
        quantity: Double,
    ): IntakeEditOutcome = editIntakeValues(original.id, timestampMs, quantity, original)

    internal suspend fun editIntakeDoseIfUnchanged(
        original: IntakeEventEntity,
        timestampMs: Long?,
        totalDose: Double,
    ): IntakeEditOutcome = editIntakeValues(original.id, timestampMs, original.quantity, original, totalDose)

    /** Undo an edit's requested values without replacing later stock with an old snapshot. */
    suspend fun restoreIntakeEdit(expected: IntakeEventEntity, previous: IntakeEventEntity): IntakeEditOutcome = db.withTransaction {
        if (dao.intakeById(expected.id) != expected) return@withTransaction IntakeEditOutcome.Invalid
        if (previous.copy(timestampMs = expected.timestampMs, timestampUtc = expected.timestampUtc,
                dose = expected.dose, quantity = expected.quantity, appliedStockDelta = expected.appliedStockDelta) != expected)
            return@withTransaction IntakeEditOutcome.Invalid
        val substance = dao.substanceById(expected.substanceId) ?: return@withTransaction IntakeEditOutcome.NotFound
        if (!substance.stockUnit.equals(expected.doseUnit, ignoreCase = true)) return@withTransaction IntakeEditOutcome.UnsupportedUnits
        if (!previous.totalDose.isFinite() || previous.totalDose <= 0.0 || !expected.totalDose.isFinite() ||
            expected.totalDose <= 0.0 || !previous.appliedStockDelta.isFinite() ||
            previous.appliedStockDelta > 0.0 || !expected.appliedStockDelta.isFinite() || expected.appliedStockDelta > 0.0 ||
            !substance.stockCurrent.isFinite() || substance.stockCurrent < 0.0) return@withTransaction IntakeEditOutcome.Invalid
        val unchangedStockEffect = previous.appliedStockDelta == expected.appliedStockDelta
        val available = substance.stockCurrent - expected.appliedStockDelta
        val stock = if (unchangedStockEffect) substance.stockCurrent else (available + previous.appliedStockDelta).coerceAtLeast(0.0)
        val applied = if (unchangedStockEffect) expected.appliedStockDelta else stock - available
        if (!available.isFinite() || !stock.isFinite() || !applied.isFinite()) return@withTransaction IntakeEditOutcome.Invalid
        dao.updateIntake(previous.copy(appliedStockDelta = applied))
        if (applied != expected.appliedStockDelta) {
            dao.updateStock(expected.substanceId, stock)
            val now = System.currentTimeMillis()
            dao.insertStockAdjustment(StockAdjustmentEntity(substanceId = expected.substanceId,
                timestampMs = now, timestampUtc = now, delta = applied - expected.appliedStockDelta,
                note = "undo intake edit:${expected.id}", resultingStock = stock))
        }
        IntakeEditOutcome.Updated
    }

    private suspend fun editIntakeValues(
        id: Long,
        editedTimestampMs: Long?,
        quantity: Double,
        original: IntakeEventEntity? = null,
        enteredDose: Double? = null,
    ): IntakeEditOutcome = db.withTransaction {
        if (!quantity.isFinite() || quantity <= 0.0) return@withTransaction IntakeEditOutcome.Invalid
        val intake = dao.intakeById(id) ?: return@withTransaction IntakeEditOutcome.NotFound
        if (original != null && original != intake) return@withTransaction IntakeEditOutcome.Changed
        val timestampMs = editedTimestampMs ?: intake.timestampMs
        val timestampUtc = editedTimestampMs ?: intake.timestampUtc
        val substance = dao.substanceById(intake.substanceId) ?: return@withTransaction IntakeEditOutcome.NotFound
        if (!substance.stockUnit.equals(intake.doseUnit, ignoreCase = true)) return@withTransaction IntakeEditOutcome.UnsupportedUnits
        val dose = if (enteredDose == null) intake.dose else
            intake.perUnitDose(enteredDose) ?: return@withTransaction IntakeEditOutcome.Invalid
        val amount = enteredDose ?: intakeAmount(dose, quantity)
        if (!amount.isFinite() || amount <= 0.0) return@withTransaction IntakeEditOutcome.Invalid
        val sameAmount = intake.dose == dose && intake.quantity == quantity
        if (sameAmount && intake.timestampMs == timestampMs && intake.timestampUtc == timestampUtc) {
            return@withTransaction IntakeEditOutcome.Updated
        }
        // As for a button tap, record the requested quantity in full and clamp the stock to zero.
        // Refund only the original effective decrement before applying the edited quantity.
        // A time-only edit must not consume a later restock for an earlier shortfall.
        val restoredStock = substance.stockCurrent - intake.appliedStockDelta
        if (!restoredStock.isFinite() || restoredStock < 0.0) return@withTransaction IntakeEditOutcome.Invalid
        val correctedStock = if (sameAmount) substance.stockCurrent else
            (restoredStock - amount).coerceAtLeast(0.0)
        val newApplied = if (sameAmount) intake.appliedStockDelta else correctedStock - restoredStock
        if (!correctedStock.isFinite() || !newApplied.isFinite()) return@withTransaction IntakeEditOutcome.Invalid
        dao.updateIntake(
            intake.copy(
                timestampMs = timestampMs,
                timestampUtc = timestampUtc,
                dose = dose,
                quantity = quantity,
                appliedStockDelta = newApplied,
            )
        )
        if (newApplied != intake.appliedStockDelta) {
            dao.updateStock(intake.substanceId, correctedStock)
            val now = System.currentTimeMillis()
            dao.insertStockAdjustment(
            StockAdjustmentEntity(
                substanceId = intake.substanceId,
                timestampMs = now,
                timestampUtc = now,
                delta = newApplied - intake.appliedStockDelta,
                note = "edit intake:$id",
                resultingStock = correctedStock,
            )
            )
        }
        IntakeEditOutcome.Updated
    }

    suspend fun historyPage(limit: Int = 100, offset: Int = 0): List<IntakeEventEntity> =
        dao.historyPage(limit.coerceIn(1, 200), offset.coerceAtLeast(0))

    /** Filter before limiting, so a busy unrelated substance cannot hide this history. */
    internal fun observeIntakes(substanceId: Long, limit: Int): Flow<List<IntakeEventEntity>> {
        require(limit > 0)
        return intakeChanges.map { dao.intakePage(substanceId, limit, 0) }.distinctUntilChanged()
    }

    suspend fun adjustStock(
        substanceId: Long,
        delta: Double,
        note: String?,
        expectedUnit: String? = null,
    ): StockOutcome = db.withTransaction {
        if (!delta.isFinite()) return@withTransaction StockOutcome.Invalid
        val substance = dao.substanceById(substanceId) ?: return@withTransaction StockOutcome.NotFound
        if (expectedUnit != null) {
            if (substance.archived) return@withTransaction StockOutcome.NotFound
            if (!substance.stockUnit.equals(expectedUnit, ignoreCase = true)) return@withTransaction StockOutcome.UnitChanged
        }
        saveStockBalance(substance, substance.stockCurrent + delta, note)
    }

    suspend fun setStock(substanceId: Long, target: Double, note: String? = "set stock"): StockOutcome = db.withTransaction {
        if (!target.isFinite() || target < 0.0) return@withTransaction StockOutcome.Invalid
        val substance = dao.substanceById(substanceId) ?: return@withTransaction StockOutcome.NotFound
        saveStockBalance(substance, target, note)
    }

    private suspend fun saveStockBalance(substance: SubstanceEntity, target: Double, note: String?): StockOutcome {
        if (!target.isFinite() || !(target - substance.stockCurrent).isFinite()) return StockOutcome.Invalid
        if (target == substance.stockCurrent) return StockOutcome.NoChange
        if (target < 0.0) return StockOutcome.Insufficient(substance.stockCurrent)
        dao.updateStock(substance.id, target)
        return recordStockAdjustment(substance, target, note)
    }

    private suspend fun recordStockAdjustment(
        substance: SubstanceEntity,
        target: Double,
        note: String?,
    ): StockOutcome.Applied {
        val delta = target - substance.stockCurrent
        val now = System.currentTimeMillis()
        dao.insertStockAdjustment(
            StockAdjustmentEntity(
                substanceId = substance.id,
                timestampMs = now,
                timestampUtc = now,
                delta = delta,
                note = note?.takeIf { it.isNotBlank() },
                resultingStock = target,
            ),
        )
        return StockOutcome.Applied(delta, target)
    }

    suspend fun savePrescription(prescription: PrescriptionEntity): Long = db.withTransaction {
        require(prescription.hasValidDosing())
        val value = prescription.copy(
            prescriptionDateUtc = UtcDateCodec.prescriptionIsoUtc(prescription.prescriptionEpochDay),
        )
        if (value.id == 0L) return@withTransaction dao.insertPrescription(value)
        check(dao.updatePrescription(value) == 1) { "Prescription no longer exists" }
        value.id
    }

    internal suspend fun editPrescriptionIfUnchanged(
        original: PrescriptionEntity,
        edited: PrescriptionEntity,
    ): PrescriptionEditOutcome = db.withTransaction {
        if (original.id == 0L || edited.id != original.id || edited.substanceId != original.substanceId ||
            edited.canonicalId != original.canonicalId || !edited.hasValidDosing()
        ) return@withTransaction PrescriptionEditOutcome.Invalid

        val current = dao.prescriptionById(original.id) ?: return@withTransaction PrescriptionEditOutcome.Missing
        if (current != original) return@withTransaction PrescriptionEditOutcome.Changed
        if (edited == current) return@withTransaction PrescriptionEditOutcome.Saved

        val dateUtc = if (edited.prescriptionEpochDay == current.prescriptionEpochDay) current.prescriptionDateUtc
            else UtcDateCodec.prescriptionIsoUtc(edited.prescriptionEpochDay)
        val value = edited.copy(prescriptionDateUtc = dateUtc)
        if (dao.updatePrescription(value) != 1) return@withTransaction PrescriptionEditOutcome.Missing
        if (value.frequencyPeriod != current.frequencyPeriod || value.frequencyCount != current.frequencyCount || value.doseMg != current.doseMg) {
            initializeMissingDailyPlan(value)
        }
        PrescriptionEditOutcome.Saved
    }

    private fun PrescriptionEntity.hasValidDosing(): Boolean =
        packageDoseCount > 0 && remainingDoses in 0..packageDoseCount && doseMg.isFinite() && doseMg > 0.0 &&
            frequencyCount > 0 && (frequencyPeriod == "DAY" || frequencyPeriod == "WEEK")

    suspend fun createPrescription(draft: PrescriptionDraft): Long = db.withTransaction {
        val canonical = canonicalName(draft.name)
        require(canonical.isNotEmpty())
        val matches = dao.substancesByCanonicalName(canonical)
        val substanceId = matches.firstOrNull { !it.archived }?.id
            ?: matches.firstOrNull()?.let { archived -> dao.restoreSubstance(archived.id); archived.id }
            ?: dao.insertSubstance(
                SubstanceEntity(
                    name = draft.name.trim(), canonicalName = canonical, type = SubstanceTypes.FARMACO,
                    stockCurrent = 0.0, stockUnit = "mg", dosePerIntake = draft.doseMg, doseUnit = "mg",
                    dailyFrequency = if (draft.frequencyPeriod == "DAY") draft.frequencyCount else 0,
                    startEpochDay = LocalDate.now().toEpochDay(), forever = true,
                )
            )
        val prescriptionId = savePrescription(
            PrescriptionEntity(
                substanceId = substanceId,
                prescriptionEpochDay = draft.prescriptionEpochDay,
                quantityPrescribed = draft.packageDoseCount.toDouble(),
                refillEveryMonths = 1,
                orderEpochDay = draft.orderEpochDay,
                packageDoseCount = draft.packageDoseCount,
                remainingDoses = draft.remainingDoses,
                doseMg = draft.doseMg,
                frequencyPeriod = draft.frequencyPeriod,
                frequencyCount = draft.frequencyCount,
                doctorContactId = draft.doctorContactId,
                financeTransactionId = draft.financeTransactionId,
            )
        )
        dao.prescriptionById(prescriptionId)?.let { initializeMissingDailyPlan(it) }
        prescriptionId
    }

    private suspend fun initializeMissingDailyPlan(prescription: PrescriptionEntity) {
        if (prescription.frequencyPeriod != "DAY" || prescription.remainingDoses <= 0 ||
            dao.currentPrescription(prescription.substanceId)?.id != prescription.id) return
        val substance = dao.substanceById(prescription.substanceId) ?: return
        if (substance.archived || substance.prn || substance.dailyFrequency > 0 || substance.doseTimesCsv.isNotBlank() ||
            !substance.stockUnit.equals("mg", ignoreCase = true) || !substance.doseUnit.equals("mg", ignoreCase = true)) return
        dao.updateSubstance(substance.copy(dailyFrequency = prescription.frequencyCount, dosePerIntake = prescription.doseMg))
    }

    suspend fun prescriptionPrefill(substanceId: Long): PrescriptionEntity? = dao.latestPrescription(substanceId)
    suspend fun prescriptionPrefill(name: String): PrescriptionEntity? =
        dao.substancesByCanonicalName(canonicalName(name)).firstOrNull()?.let { dao.latestPrescription(it.id) }
    suspend fun doctorChoices(query: String): List<DoctorChoice> = dao.doctorChoices(query.trim())
    suspend fun doctorName(contactId: Long): String? = dao.doctorName(contactId)
    suspend fun recentMatchingCosts(name: String): List<CostChoice> = dao.recentMatchingCosts(name)
    suspend fun costAmount(transactionId: Long): String? = dao.costAmount(transactionId)

    suspend fun deletePrescription(id: Long) = db.withTransaction { dao.deletePrescription(id) }

    suspend fun saveInteractionRule(
        rule: InteractionRuleEntity,
        targetKind: String,
        targetSubstanceId: Long?,
    ) {
        db.withTransaction {
            require(rule.sourceSubstanceId != targetSubstanceId)
            require(rule.avoidBeforeHours >= 0.0 && rule.avoidAfterHours >= 0.0)
            val ruleId = if (rule.id == 0L) dao.upsertInteractionRule(rule) else {
                dao.updateInteractionRule(rule)
                rule.id
            }
            dao.deleteInteractionTargets(ruleId)
            dao.upsertInteractionTarget(
                InteractionTargetEntity(
                    ruleId = ruleId,
                    targetSubstanceId = targetSubstanceId,
                    targetKind = targetKind,
                )
            )
        }
    }

    suspend fun deleteInteractionRule(ruleId: Long) = db.withTransaction { dao.deleteInteractionRule(ruleId) }

    suspend fun saveMacro(macro: MacroEntity, substanceIds: List<Long>): Long = db.withTransaction {
        require(macro.name.isNotBlank() && substanceIds.isNotEmpty())
        val id = dao.upsertMacro(macro.copy(name = macro.name.trim()))
        dao.deleteMacroItems(id)
        substanceIds.distinct().forEach { dao.upsertMacroItem(MacroItemEntity(macroId = id, substanceId = it)) }
        id
    }

    suspend fun deleteMacro(macroId: Long) = db.withTransaction { dao.deleteMacro(macroId) }

    suspend fun saveNotifications(plans: List<com.gernalix.sostanze.domain.NotificationPlan>) {
        plans.forEach { plan ->
            dao.upsertNotificationState(
                NotificationStateEntity(
                    kind = plan.kind,
                    entityId = plan.entityId,
                    scheduledForMs = plan.scheduledForMs,
                    scheduledForUtc = plan.scheduledForMs,
                )
            )
        }
    }

    suspend fun archiveSubstance(substanceId: Long) {
        dao.archiveSubstance(substanceId)
        com.gernalix.personalhub.core.hubcontext.HubContextRuntime.canonicalLifecycleChangedIfInitialized(
            com.gernalix.personalhub.contracts.database.HubEntityRef("substances", "substance", substanceId.toString()),
        )
    }

    suspend fun restoreSubstance(substanceId: Long) {
        db.withTransaction { dao.restoreSubstance(substanceId) }
        com.gernalix.personalhub.core.hubcontext.HubContextRuntime.canonicalLifecycleChangedIfInitialized(
            com.gernalix.personalhub.contracts.database.HubEntityRef("substances", "substance", substanceId.toString()),
        )
    }
}

data class IntakeUndoToken(val intakeIds: List<Long>)

data class PrescriptionDraft(
    val name: String,
    val packageDoseCount: Int,
    val remainingDoses: Int = packageDoseCount,
    val doseMg: Double,
    val frequencyPeriod: String,
    val frequencyCount: Int,
    val orderEpochDay: Long = LocalDate.now().toEpochDay(),
    val prescriptionEpochDay: Long = LocalDate.now().toEpochDay(),
    val doctorContactId: Long? = null,
    val financeTransactionId: Long? = null,
)

fun SubstanceEntity.toPlan(): SubstancePlan =
    SubstancePlan(
        id = id,
        name = name,
        type = type,
        stockCurrent = stockCurrent,
        stockUnit = stockUnit,
        dosePerIntake = dosePerIntake,
        doseUnit = doseUnit,
        dailyFrequency = dailyFrequency,
        startEpochDay = startEpochDay,
        endEpochDay = endEpochDay,
        forever = forever,
        archived = archived,
        prn = prn,
        doseTimesCsv = doseTimesCsv,
        daysMask = daysMask,
    )

private fun SubstanceEntity.validatedUnits(): SubstanceEntity {
    require(stockCurrent.isFinite() && stockCurrent >= 0.0 && dosePerIntake.isFinite() && dosePerIntake > 0.0)
    require(stockUnit.isNotBlank() && doseUnit.isNotBlank())
    return this
}

fun canonicalName(value: String): String = value.trim().lowercase(java.util.Locale.ROOT)

internal data class SubstanceTagEdit(val originalNames: Map<String, String>, val names: List<String>)

sealed interface SubstanceSaveOutcome {
    data class Saved(val id: Long) : SubstanceSaveOutcome
    data class Duplicate(val existingId: Long) : SubstanceSaveOutcome
    data class RestoreRequired(val archivedId: Long) : SubstanceSaveOutcome
    data class Invalid(val field: String) : SubstanceSaveOutcome
    data object Changed : SubstanceSaveOutcome
    data object Missing : SubstanceSaveOutcome
    data object StorageFailed : SubstanceSaveOutcome
}

sealed interface IntakeOutcome {
    data class Recorded(val id: Long, val warningSource: String? = null) : IntakeOutcome
    data class Blocked(val source: String, val untilMs: Long) : IntakeOutcome
    data class Early(val recommendedAtMs: Long) : IntakeOutcome
    data class Warning(val source: String, val untilMs: Long) : IntakeOutcome
    data object InsufficientStock : IntakeOutcome
    data object UnsupportedUnits : IntakeOutcome
    data object InvalidQuantity : IntakeOutcome
    data object Duplicate : IntakeOutcome
    data object Archived : IntakeOutcome
    data object NotFound : IntakeOutcome
    data object StorageFailed : IntakeOutcome
}

sealed interface StockOutcome {
    data class Applied(val actualDelta: Double, val resultingStock: Double) : StockOutcome
    data class Insufficient(val available: Double) : StockOutcome
    data object NoChange : StockOutcome
    data object NotFound : StockOutcome
    data object Invalid : StockOutcome
    data object UnitChanged : StockOutcome
    data object StorageFailed : StockOutcome
}

sealed interface IntakeEditOutcome {
    data object Updated : IntakeEditOutcome
    data object Invalid : IntakeEditOutcome
    data object NotFound : IntakeEditOutcome
    data object UnsupportedUnits : IntakeEditOutcome
    data object StorageFailed : IntakeEditOutcome
    data object Changed : IntakeEditOutcome
}

internal enum class PrescriptionEditOutcome { Saved, Missing, Changed, Invalid, StorageFailed }

fun IntakeEventEntity.toRecord(): IntakeRecord =
    IntakeRecord(
        id = id,
        substanceId = substanceId,
        timestampMs = timestampMs,
        dose = dose,
        quantity = quantity,
    )

fun InteractionRuleEntity.toPlan(targets: List<InteractionTargetEntity>): InteractionRulePlan {
    val ruleTargets = targets.filter { it.ruleId == id }
    return InteractionRulePlan(
        id = id,
        sourceSubstanceId = sourceSubstanceId,
        avoidBeforeHours = avoidBeforeHours,
        avoidAfterHours = avoidAfterHours,
        enforcement = if (enforcement == InteractionEnforcement.WARN) {
            InteractionEnforcementMode.WARN
        } else {
            InteractionEnforcementMode.BLOCK
        },
        allPresentAndFuture = ruleTargets.any { it.targetKind == InteractionTargetKinds.ALL_PRESENT_AND_FUTURE },
        targetSubstanceIds = ruleTargets.mapNotNull { it.targetSubstanceId }.toSet(),
    )
}
