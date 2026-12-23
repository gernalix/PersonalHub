package com.example.multitimetracker.capsules.chains.public

import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.TaskChainStep

sealed interface ChainAdvancePlan {
    data object Unchanged : ChainAdvancePlan
    data class Completed(val previous: ActiveChainRun, val chainName: String) : ChainAdvancePlan
    data class NextStep(val previous: ActiveChainRun, val chainName: String, val stepIndex: Int,
                        val title: String, val tagIds: Set<Long>) : ChainAdvancePlan
}

/** Chain-owned calculation only. Session allocation, DB commit and Android effects
 * belong to the calling transition, so the entire stop/advance can share a transaction. */
object ChainTransitionPolicy {
    fun onSessionStop(snapshot: ChainsSnapshot, stoppedSessionId: Long, tags: List<Tag>): ChainAdvancePlan {
        val run = snapshot.activeChainRun ?: return ChainAdvancePlan.Unchanged
        if (run.currentSessionId != stoppedSessionId) return ChainAdvancePlan.Unchanged
        val chain = snapshot.chains.firstOrNull { it.id == run.chainId && !it.isDeleted }
            ?: return ChainAdvancePlan.Unchanged
        check(run.stepIndex in chain.steps.indices) { "Invalid active chain step" }
        val index = run.stepIndex + 1
        val step = chain.steps.getOrNull(index) ?: return ChainAdvancePlan.Completed(run, chain.name)
        return ChainAdvancePlan.NextStep(run, chain.name, index,
            stepTitle(step, tags, "Step ${index + 1}"), step.tagIds.toSet())
    }

    fun stepTitle(step: TaskChainStep, tags: List<Tag>, fallback: String): String =
        step.name.trim().ifBlank {
            tags.filter { it.id in step.tagIds && !it.isDeleted }.map { it.name }
                .takeIf { it.isNotEmpty() }?.joinToString(" + ") ?: fallback
        }
}
