package com.gernalix.sostanze.notifications

import androidx.room.withTransaction
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.toPlan
import com.gernalix.sostanze.domain.DoseButtonState
import com.gernalix.sostanze.domain.InteractionRulePlan
import com.gernalix.sostanze.domain.NotificationPlan
import com.gernalix.sostanze.domain.SostanzeEngine
import com.gernalix.sostanze.domain.SubstancePlan
import com.gernalix.sostanze.domain.blockingDeadlineMs
import com.gernalix.sostanze.domain.hasMissedDose
import com.gernalix.sostanze.domain.startOfDayMs
import com.gernalix.sostanze.domain.toLocalDate
import java.time.LocalDate
import java.time.ZoneId

internal class SostanzeNotificationPlans(private val db: PersonalHubDatabase) {
    private val dao = db.dao()
    private val repository = SostanzeRepository(db)

    suspend fun upcoming(nowMs: Long, zone: ZoneId): Set<NotificationPlan> = db.withTransaction {
        val substances = dao.allSubstances().map { it.toPlan() }
        val rules = rules()
        val intakes = repository.intakesForDoseState(nowMs, zone, SostanzeEngine.interactionLookbackMs(rules))
        val today = nowMs.toLocalDate(zone)
        val states = substances.filterNot { it.archived }.map {
            SostanzeEngine.doseState(it, intakes, rules, substances, nowMs, zone)
        }
        buildSet {
            addAll(SostanzeEngine.interactionEndNotifications(states))
            for (state in states) {
                val day = nextMissedDoseCheck(state, today)
                day?.let { add(NotificationPlan(MISSED, state.substance.id, it.plusDays(1).startOfDayMs(zone))) }
            }
            dao.refillAlertPrescriptions().forEach { prescription ->
                val at = refillAt(prescription, zone)
                if (at > nowMs) add(NotificationPlan(REFILL, prescription.substanceId, at))
            }
        }
    }

    suspend fun currentLabel(plan: NotificationPlan, nowMs: Long, zone: ZoneId): String? = db.withTransaction {
        if (!isDeliverableAt(plan, nowMs)) return@withTransaction null
        val target = dao.substanceById(plan.entityId)?.takeUnless { it.archived }?.toPlan()
            ?: return@withTransaction null
        val valid = when (plan.kind) {
            REFILL -> dao.refillAlertPrescriptions().any {
                it.substanceId == target.id && refillAt(it, zone) == plan.scheduledForMs
            }
            INTERACTION, MISSED -> {
                val beforeDeadline = plan.scheduledForMs - 1L
                val substances = dao.allSubstances().map { it.toPlan() }
                val rules = rules()
                val state = doseState(target, substances, rules, beforeDeadline, zone)
                if (plan.kind == INTERACTION) {
                    state.blockingDeadlineMs == plan.scheduledForMs &&
                        doseState(target, substances, rules, nowMs, zone).blockingDeadlineMs == null
                } else {
                    val day = beforeDeadline.toLocalDate(zone)
                    day.plusDays(1).startOfDayMs(zone) == plan.scheduledForMs && state.hasMissedDose
                }
            }
            else -> false
        }
        target.name.takeIf { valid }
    }

    private suspend fun rules(): List<InteractionRulePlan> {
        val targets = dao.allInteractionTargets().groupBy { it.ruleId }
        return dao.allInteractionRules().map { it.toPlan(targets[it.id].orEmpty()) }
    }

    private suspend fun doseState(
        target: SubstancePlan,
        substances: List<SubstancePlan>,
        rules: List<InteractionRulePlan>,
        referenceMs: Long,
        zone: ZoneId,
    ): DoseButtonState {
        val intakes = repository.intakesForDoseState(
            referenceMs, zone, SostanzeEngine.interactionLookbackMs(rules, target.id),
        )
        return SostanzeEngine.doseState(target, intakes, rules, substances, referenceMs, zone)
    }

    private fun nextMissedDoseCheck(state: DoseButtonState, today: LocalDate): LocalDate? {
        val substance = state.substance
        if (substance.prn) return null
        if (state.dosesPlannedToday > state.dosesDoneToday) return today
        if (substance.dailyFrequency <= 0 && substance.doseTimesCsv.isBlank()) return null
        // Keep one check per regimen. After it runs, plan the next applicable day.
        val start = maxOf(today.plusDays(1), LocalDate.ofEpochDay(substance.startEpochDay))
        return (0L..6L).asSequence().map(start::plusDays).firstOrNull {
            SostanzeEngine.isRegimenActive(substance, it)
        }
    }

    private fun refillAt(prescription: PrescriptionEntity, zone: ZoneId): Long =
        SostanzeEngine.nextRefillDate(prescription.prescriptionEpochDay, prescription.refillEveryMonths)
            .startOfDayMs(zone)

    companion object {
        const val REFILL = "refill"
        const val MISSED = "missed_dose"
        const val INTERACTION = "interaction_end"
        val kinds = setOf(REFILL, MISSED, INTERACTION)

        // A block-end message describes a recent transition, not historical availability.
        // Leave a bounded allowance for Android's inexact alarm/worker delivery.
        const val INTERACTION_GRACE_MS = 15 * 60_000L

        fun isDeliverableAt(plan: NotificationPlan, nowMs: Long): Boolean =
            plan.scheduledForMs > 0L && plan.scheduledForMs <= nowMs &&
                (plan.kind != INTERACTION || nowMs - plan.scheduledForMs <= INTERACTION_GRACE_MS)
    }
}
