package com.example.multitimetracker

import com.example.multitimetracker.capsules.chains.public.*
import com.example.multitimetracker.model.*
import org.junit.Assert.*
import org.junit.Test

class ChainTransitionPolicyTest {
    private val run = ActiveChainRun(7, 0, 10)
    private val tags = listOf(Tag(1, "First", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null),
        Tag(2, "Deleted", isDeleted = true, activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null))
    private fun snapshot(steps: List<TaskChainStep>, active: ActiveChainRun? = run) =
        ChainsSnapshot(listOf(TaskChain(7, "Chain", steps)), active)

    @Test fun unrelatedSessionOrNoActiveRunDoesNotAdvance() {
        assertEquals(ChainAdvancePlan.Unchanged, ChainTransitionPolicy.onSessionStop(
            snapshot(listOf(TaskChainStep()), null), 10, tags))
        assertEquals(ChainAdvancePlan.Unchanged, ChainTransitionPolicy.onSessionStop(
            snapshot(listOf(TaskChainStep())), 99, tags))
    }

    @Test fun lastStepCompletesWithoutAllocatingANewSession() {
        assertEquals(ChainAdvancePlan.Completed(run, "Chain"),
            ChainTransitionPolicy.onSessionStop(snapshot(listOf(TaskChainStep("Last"))), 10, tags))
    }

    @Test fun nextStepCapturesItsTitleIndexAndTagsWithoutMutatingTheRun() {
        val mutableIds = mutableSetOf(1L)
        val original = snapshot(listOf(TaskChainStep("First"), TaskChainStep("  Next  ", tagIds = mutableIds)))
        val plan = ChainTransitionPolicy.onSessionStop(original, 10, tags) as ChainAdvancePlan.NextStep
        mutableIds.clear()
        assertEquals("Next", plan.title)
        assertEquals(1, plan.stepIndex)
        assertEquals(setOf(1L), plan.tagIds)
        assertEquals(run, original.activeChainRun)
        assertEquals(10L, plan.previous.currentSessionId) // Allocation belongs to the future DB transaction.
    }

    @Test fun derivedTitlePreservesTagOrderExcludesDeletedAndFallsBackWhenNoNamesExist() {
        assertEquals("First", ChainTransitionPolicy.stepTitle(TaskChainStep(tagIds = setOf(2, 1)), tags, "Step 2"))
        assertEquals("Step 2", ChainTransitionPolicy.stepTitle(TaskChainStep(tagIds = setOf(2)), tags, "Step 2"))
    }

    @Test fun missingOrDeletedChainDoesNotInventANextStep() {
        assertEquals(ChainAdvancePlan.Unchanged, ChainTransitionPolicy.onSessionStop(ChainsSnapshot(emptyList(), run), 10, tags))
        assertEquals(ChainAdvancePlan.Unchanged, ChainTransitionPolicy.onSessionStop(
            ChainsSnapshot(listOf(TaskChain(7, "Deleted", listOf(TaskChainStep()), isDeleted = true)), run), 10, tags))
    }

    @Test fun invalidActiveIndexFailsClosedInsteadOfSkippingOrCompletingTheWrongStep() {
        for (index in listOf(-1, 2, Int.MAX_VALUE)) {
            try {
                ChainTransitionPolicy.onSessionStop(snapshot(listOf(TaskChainStep()), run.copy(stepIndex = index)), 10, tags)
                fail("Invalid step must not become a valid transition")
            } catch (_: IllegalStateException) { }
        }
    }
}
