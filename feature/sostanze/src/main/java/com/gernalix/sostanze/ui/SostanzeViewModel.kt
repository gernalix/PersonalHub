package com.gernalix.sostanze.ui

import android.app.Application
import android.util.Log
import com.gernalix.personalhub.core.ui.HubFeedback
import com.gernalix.sostanze.R
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.contracts.database.HubTagAssignmentView
import com.gernalix.personalhub.contracts.database.HubTagEntity
import com.gernalix.sostanze.data.IntakeUndoToken
import com.gernalix.sostanze.data.doseLabel
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.IntakeEditOutcome
import com.gernalix.sostanze.data.PrescriptionEditOutcome
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.MacroEntity
import com.gernalix.sostanze.data.InteractionTargetKinds
import com.gernalix.sostanze.data.InteractionRuleEntity
import com.gernalix.sostanze.data.InteractionTargetEntity
import com.gernalix.sostanze.data.DoctorChoice
import com.gernalix.sostanze.data.CostChoice
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.PrescriptionDraft
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.StockOutcome
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTagEdit
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.data.UtcDateCodec
import com.gernalix.sostanze.data.toPlan
import com.gernalix.sostanze.domain.DoseButtonState
import com.gernalix.sostanze.domain.DoseSection
import com.gernalix.sostanze.domain.SostanzeEngine
import com.gernalix.sostanze.domain.StockCoverage
import com.gernalix.sostanze.notifications.SostanzeNotificationScheduler
import com.gernalix.sostanze.notifications.SostanzeRandomAlertWindow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PrescriptionUi(
    val prescription: PrescriptionEntity,
    val substanceName: String,
    val nextRefillDate: LocalDate,
    val doctorName: String? = null,
    val costAmount: String? = null,
)

data class StockUi(
    val substance: SubstanceEntity,
    val coverage: StockCoverage,
)

data class HistoryUi(
    val intake: IntakeEventEntity,
    val substanceName: String,
    val ghost: Boolean = false,
) {
    val doseText: String get() = intake.doseLabel
    val id: Long get() = intake.id
    val substanceId: Long get() = intake.substanceId
    val timestampMs: Long get() = if (intake.timestampUtc == 0L) intake.timestampMs else intake.timestampUtc
}

data class MacroUi(
    val macro: MacroEntity,
    val items: List<SubstanceEntity>,
)


data class SostanzeUiState(
    val substances: List<SubstanceEntity> = emptyList(),
    val doseStates: List<DoseButtonState> = emptyList(),
    val stockRows: List<StockUi> = emptyList(),
    val prescriptions: List<PrescriptionUi> = emptyList(),
    val history: List<HistoryUi> = emptyList(),
    val macros: List<MacroUi> = emptyList(),
    val interactionRules: List<InteractionRuleEntity> = emptyList(),
    val interactionTargets: List<InteractionTargetEntity> = emptyList(),
    val tagsBySubstance: Map<Long, List<HubTagEntity>> = emptyMap(),
    val tags: List<HubTagEntity> = emptyList(),
    val nowMs: Long = System.currentTimeMillis(),
)

internal fun groupSubstanceTags(
    substances: List<SubstanceEntity>,
    tags: List<HubTagEntity>,
    assignments: List<HubTagAssignmentView>,
): Map<Long, List<HubTagEntity>> {
    val byReference = buildMap {
        substances.forEach { put(it.id.toString(), it.id) }
        substances.forEach { if (it.canonicalId.isNotBlank()) put(it.canonicalId, it.id) }
    }
    val byTagId = tags.associateBy(HubTagEntity::id)
    return assignments.asSequence()
        .filter { it.moduleId == "substances" && it.entityKind == "substance" }
        .mapNotNull { assignment ->
            val substanceId = byReference[assignment.canonicalId] ?: return@mapNotNull null
            val tag = byTagId[assignment.tagId] ?: return@mapNotNull null
            substanceId to tag
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, values) -> values.distinctBy(HubTagEntity::id).sortedBy { it.name.lowercase() } }
}

class SostanzeViewModel(application: Application) : AndroidViewModel(application) {
    private val database = PersonalHubDatabase.get(application)
    private val repository = SostanzeRepository(database)
    private val nowMs = MutableStateFlow(System.currentTimeMillis())
    private val secondaryStateEnabled = MutableStateFlow(false)
    private var maintenanceStarted = false

    @OptIn(ExperimentalCoroutinesApi::class)
    private val snapshot = secondaryStateEnabled.flatMapLatest { enabled ->
        if (enabled) repository.snapshot else repository.homeSnapshot
    }

    val uiState = combine(snapshot, nowMs, repository.tags, repository.tagAssignments) { snapshot, now, tags, assignments ->
        val substances = snapshot.substances
        val plans = substances.map { it.toPlan() }
        val targetsByRule = snapshot.interactionTargets.groupBy { it.ruleId }
        val rules = snapshot.interactionRules.map { it.toPlan(targetsByRule[it.id].orEmpty()) }
        val zone = ZoneId.systemDefault()
        // The recent list is for browsing. Dose state must also include older intakes
        // within the active interval, even when those rows no longer fit the list.
        val intakes = repository.intakesForDoseState(now, zone, SostanzeEngine.interactionLookbackMs(rules))
        val doseStates = plans
            .map { plan -> SostanzeEngine.doseState(plan, intakes, rules, plans, now, zone) }
            .sortedWith(
                compareBy<DoseButtonState> { sectionOrder(it.section) }
                    .thenBy { it.nextIdealMs ?: Long.MAX_VALUE }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.substance.name }
            )
        val stockRows = substances
            .filter { !it.archived }
            .map { entity -> StockUi(entity, SostanzeEngine.stockCoverage(entity.toPlan())) }
            .sortedBy { it.coverage.daysCovered ?: Double.MAX_VALUE }
        val nameById = substances.associateBy({ it.id }, { it.name })
        val tagsBySubstance = groupSubstanceTags(substances, tags, assignments)
        val substanceById = substances.associateBy { it.id }
        val prescriptions = snapshot.prescriptionDetails.map { detail ->
            val prescription = detail.prescription
            PrescriptionUi(
                prescription = prescription,
                substanceName = nameById[prescription.substanceId].orEmpty(),
                nextRefillDate = SostanzeEngine.nextRefillDate(
                    prescription.prescriptionEpochDay,
                    prescription.refillEveryMonths
                ),
                doctorName = detail.doctorName,
                costAmount = detail.costAmount,
            )
        }
        val history = snapshot.intakes
            .sortedByDescending { it.timestampMs }
            .mapNotNull { intake ->
                val substance = substanceById[intake.substanceId] ?: return@mapNotNull null
                HistoryUi(
                    intake = intake,
                    substanceName = substance.name,
                )
            }
        val macros = snapshot.macros.map { macro ->
            MacroUi(
                macro = macro,
                items = snapshot.macroItems
                    .filter { it.macroId == macro.id }
                    .mapNotNull { substanceById[it.substanceId] }
            )
        }
        SostanzeUiState(
            substances = substances,
            doseStates = doseStates,
            stockRows = stockRows,
            prescriptions = prescriptions,
            history = history,
            macros = macros,
            interactionRules = snapshot.interactionRules,
            interactionTargets = snapshot.interactionTargets,
            nowMs = now,
            tagsBySubstance = tagsBySubstance,
            tags = tags,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SostanzeUiState())

    init {
        viewModelScope.launch {
            repository.initialize()
        }
        viewModelScope.launch { tickClock() }
    }

    fun loadSecondaryState() {
        if (maintenanceStarted) return
        maintenanceStarted = true
        secondaryStateEnabled.value = true
        SostanzeNotificationScheduler.ensureChannel(getApplication())
    }

    private suspend fun tickClock() {
        while (true) {
            nowMs.value = System.currentTimeMillis()
            delay(60_000)
        }
    }

    fun recordIntake(substanceId: Long, onResult: (IntakeOutcome, IntakeUndoToken?) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val outcome = repository.recordIntake(substanceId)
            onResult(outcome, (outcome as? IntakeOutcome.Recorded)?.let { IntakeUndoToken(listOf(it.id)) })
        }
    }

    internal fun recordChosenDose(
        substanceId: Long,
        dose: Double,
        unit: String,
        requestId: String,
        onResult: (IntakeOutcome) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                repository.recordChosenDose(substanceId, dose, unit, requestId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not record intake (${error.javaClass.simpleName})")
                IntakeOutcome.StorageFailed
            }
            onResult(result)
        }
    }

    fun recordMacro(macroId: Long, onRecorded: (List<IntakeOutcome>, IntakeUndoToken?) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            val outcomes = repository.recordMacro(macroId)
            val ids = outcomes.mapNotNull { (it as? IntakeOutcome.Recorded)?.id }
            onRecorded(outcomes, ids.takeIf { it.isNotEmpty() }?.let(::IntakeUndoToken))
        }
    }

    fun undoLastIntake(substanceId: Long) {
        viewModelScope.launch {
            intakeUndoFeedback(repository.undoLastIntake(substanceId))
        }
    }

    fun undoToken(token: IntakeUndoToken) {
        viewModelScope.launch {
            intakeUndoFeedback(repository.undoIntakes(token.intakeIds))
        }
    }

    private fun intakeUndoFeedback(success: Boolean) {
        HubFeedback.post(getApplication<Application>().getString(
            if (success) R.string.intake_undo_done else R.string.intake_undo_unavailable))
    }

    fun editIntake(original: IntakeEventEntity, timestampMs: Long?, totalDose: Double, onResult: (IntakeEditOutcome) -> Unit) {
        viewModelScope.launch {
            val result = try {
                repository.editIntakeDoseIfUnchanged(original, timestampMs, totalDose)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not save intake edit (${error.javaClass.simpleName})")
                IntakeEditOutcome.StorageFailed
            }
            onResult(result)
        }
    }

    fun deleteIntake(id: Long) {
        viewModelScope.launch { repository.deleteIntake(id) }
    }

    internal fun editPrescription(
        original: PrescriptionEntity,
        edited: PrescriptionEntity,
        onResult: (PrescriptionEditOutcome) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                repository.editPrescriptionIfUnchanged(original, edited)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not save prescription edit (${error.javaClass.simpleName})")
                PrescriptionEditOutcome.StorageFailed
            }
            onResult(result)
        }
    }

    fun createPrescription(value: PrescriptionDraft, onSaved: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val saved = try {
                repository.createPrescription(value)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not create prescription (${error.javaClass.simpleName})")
                false
            }
            onSaved(saved)
        }
    }

    internal suspend fun prescriptionPrefill(name: String): PrescriptionEntity? = repository.prescriptionPrefill(name)

    internal suspend fun doctorChoices(query: String): List<DoctorChoice> = repository.doctorChoices(query)

    internal suspend fun costChoices(name: String): List<CostChoice> = repository.recentMatchingCosts(name)

    fun deletePrescription(id: Long) {
        viewModelScope.launch { repository.deletePrescription(id) }
    }

    fun adjustStock(substance: SubstanceEntity, delta: Double, note: String?, onResult: (StockOutcome) -> Unit) {
        changeStock(onResult) {
            repository.adjustStock(substance.id, delta, note, expectedUnit = substance.stockUnit)
        }
    }

    fun setStock(substanceId: Long, target: Double, onResult: (StockOutcome) -> Unit = {}) {
        changeStock(onResult) { repository.setStock(substanceId, target) }
    }

    private fun changeStock(onResult: (StockOutcome) -> Unit, update: suspend () -> StockOutcome) {
        viewModelScope.launch {
            val result = try {
                update()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not adjust stock (${error.javaClass.simpleName})")
                StockOutcome.StorageFailed
            }
            onResult(result)
        }
    }

    internal fun saveSubstance(
        original: SubstanceEntity,
        entity: SubstanceEntity,
        tagEdit: SubstanceTagEdit?,
        preserveCurrentStock: Boolean,
        onResult: (SubstanceSaveOutcome) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                if (original.id == 0L) repository.saveSubstance(entity, tagEdit?.names)
                else repository.editSubstanceIfUnchanged(original, entity, tagEdit, preserveCurrentStock)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not save substance (${error.javaClass.simpleName})")
                SubstanceSaveOutcome.StorageFailed
            }
            onResult(result)
        }
    }

    fun saveRandomAlerts(
        substance: SubstanceEntity,
        enabled: Boolean,
        count: Int,
        window: SostanzeRandomAlertWindow,
        onSaved: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            val saved = try {
                SostanzeNotificationScheduler.saveRandomAlertConfig(
                    context = getApplication(),
                    substanceId = substance.id,
                    label = substance.name,
                    enabled = enabled,
                    count = count,
                    window = window,
                )
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Sostanze", "Could not save random alerts (${error.javaClass.simpleName})")
                false
            }
            onSaved(saved)
        }
    }

    fun archiveSubstance(id: Long) {
        viewModelScope.launch {
            repository.archiveSubstance(id)
        }
    }

    fun restoreSubstance(id: Long) {
        viewModelScope.launch { repository.restoreSubstance(id) }
    }

    fun addPrescription(substanceId: Long, quantity: Double, refillMonths: Int, alert: Boolean) {
        viewModelScope.launch {
            repository.savePrescription(
                PrescriptionEntity(
                    substanceId = substanceId,
                    prescriptionEpochDay = LocalDate.now().toEpochDay(),
                    prescriptionDateUtc = UtcDateCodec.prescriptionIsoUtc(LocalDate.now().toEpochDay()),
                    quantityPrescribed = quantity,
                    refillEveryMonths = refillMonths,
                    alertRefill = alert,
                    orderEpochDay = LocalDate.now().toEpochDay(),
                    packageDoseCount = quantity.toInt().coerceAtLeast(1),
                    remainingDoses = quantity.toInt().coerceAtLeast(1),
                    doseMg = uiState.value.substances.firstOrNull { it.id == substanceId }?.dosePerIntake ?: 1.0,
                )
            )
        }
    }

    fun saveAllFutureInteraction(ruleId: Long = 0, sourceSubstanceId: Long, beforeHours: Double, afterHours: Double) {
        viewModelScope.launch {
            repository.saveInteractionRule(
                rule = com.gernalix.sostanze.data.InteractionRuleEntity(
                    id = ruleId,
                    sourceSubstanceId = sourceSubstanceId,
                    avoidBeforeHours = beforeHours,
                    avoidAfterHours = afterHours,
                ),
                targetKind = InteractionTargetKinds.ALL_PRESENT_AND_FUTURE,
                targetSubstanceId = null,
            )
        }
    }

    fun deleteInteraction(ruleId: Long) {
        viewModelScope.launch { repository.deleteInteractionRule(ruleId) }
    }

    fun defaultNewSubstance(): SubstanceEntity =
        SubstanceEntity(
            name = "",
            type = SubstanceTypes.FARMACO,
            stockCurrent = 0.0,
            stockUnit = "mg",
            dosePerIntake = 1.0,
            doseUnit = "mg",
            dailyFrequency = 1,
            startEpochDay = LocalDate.now().toEpochDay(),
            forever = true,
        )

    fun historyFor(substanceId: Long, state: SostanzeUiState = uiState.value): List<HistoryUi> {
        return state.history.filter { it.substanceId == substanceId }.sortedByDescending { it.timestampMs }
    }

    private fun sectionOrder(section: DoseSection): Int = when (section) {
        DoseSection.DUE_TODAY -> 0
        DoseSection.LATER -> 1
        DoseSection.BLOCKED -> 2
        DoseSection.TAKEN -> 3
        DoseSection.PRN -> 4
        DoseSection.ARCHIVED -> 5
    }


}
