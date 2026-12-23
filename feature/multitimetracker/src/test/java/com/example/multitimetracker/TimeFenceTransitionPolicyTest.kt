package com.example.multitimetracker

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.capsules.alerts.controller.AlertsCapsuleViewModel
import com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent
import com.example.multitimetracker.capsules.alerts.public.TimeFenceTransitionPolicy
import com.example.multitimetracker.capsules.alerts.state.AlertsHostState
import com.example.multitimetracker.model.*
import com.gernalix.personalhub.core.alerts.AlertTaskerBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimeFenceTransitionPolicyTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val tags = listOf(Tag(7, "Captured tag", activeChildrenCount = 0, totalMs = 0, lastStartedAtMs = null))
    private fun rule(id: Long = 1, trigger: TimeFenceTrigger = TimeFenceTrigger.ON_START,
                     oneTime: Boolean = false, cooldown: Long = 0) = TimeFenceRule(
        id, "Captured message", trigger, scope = if (oneTime) TimeFenceScope.ONE_TIME else TimeFenceScope.ALWAYS,
        tagIds = setOf(7), cooldownMs = cooldown)
    private fun event(id: Long = 10, trigger: TimeFenceTrigger = TimeFenceTrigger.ON_START) =
        TimeFenceEvent(trigger, id, "Captured session", setOf(7))

    @After fun cleanup() { scope.cancel() }

    @Test fun oneTimeReservationProducesOneEffectAndDoesNotMutateTheInputRules() {
        val original = listOf(rule(oneTime = true))
        val plan = TimeFenceTransitionPolicy.plan(original, listOf(event(), event(11)), 5_000, tags)
        assertEquals(1, plan.effects.size)
        assertEquals(10L, plan.effects.single().event.sessionId)
        assertEquals("Captured session • Captured tag", plan.effects.single().title)
        assertTrue(original.single().isEnabled)
        assertNull(original.single().lastFiredAtMs)
        assertFalse(plan.rules.single().isEnabled)
        assertEquals(5_000L, plan.rules.single().lastFiredAtMs)
    }

    @Test fun cooldownBoundaryAndEarlierPlannedEffectAffectTheNextMatch() {
        val original = listOf(rule(cooldown = 1_000).copy(lastFiredAtMs = 4_000))
        assertTrue(TimeFenceTransitionPolicy.plan(original, listOf(event()), 4_999, tags).effects.isEmpty())
        val plan = TimeFenceTransitionPolicy.plan(original, listOf(event(), event(11)), 5_000, tags)
        assertEquals(1, plan.effects.size)
        assertEquals(5_000L, plan.rules.single().lastFiredAtMs)
        assertEquals(4_000L, original.single().lastFiredAtMs)
    }

    @Test fun stopThenStartPreservesEventOrderAndZeroCooldownCanMatchBothStarts() {
        val plan = TimeFenceTransitionPolicy.plan(listOf(rule(), rule(2, TimeFenceTrigger.ON_STOP)),
            listOf(event(10, TimeFenceTrigger.ON_STOP), event(11), event(12)), 5_000, tags)
        assertEquals(listOf(2L to 10L, 1L to 11L, 1L to 12L), plan.effects.map { it.rule.id to it.event.sessionId })
    }

    @Test fun disabledDeletedWrongTriggerAndNonmatchingTagsProduceNoProposedChange() {
        val original = listOf(rule().copy(isEnabled = false), rule(2).copy(isDeleted = true),
            rule(3, TimeFenceTrigger.ON_STOP), rule(4).copy(tagIds = setOf(99)))
        val plan = TimeFenceTransitionPolicy.plan(original, listOf(event()), 5_000, tags)
        assertTrue(plan.effects.isEmpty())
        assertEquals(original, plan.rules)
    }

    @Test fun andOrAndEmptyTagQueriesUseTheSameMatcherAsTheLiveHandler() {
        val original = listOf(rule().copy(tagIds = setOf(7, 8)),
            rule(2).copy(tagIds = setOf(7, 8), matchMode = TimeFenceMatchMode.OR),
            rule(3).copy(tagIds = emptySet(), matchMode = TimeFenceMatchMode.OR))
        assertEquals(listOf(2L, 3L), TimeFenceTransitionPolicy.plan(original, listOf(event()), 5_000, tags).effects.map { it.rule.id })
    }

    @Test fun plannedPayloadOwnsCopiesOfMutableCollectionsAndCapturedNames() {
        val ids = mutableSetOf(7L)
        val schedule = mutableListOf(123L)
        val eventIds = mutableSetOf(7L)
        val plan = TimeFenceTransitionPolicy.plan(listOf(rule().copy(tagIds = ids, randomAlertScheduledAtMs = schedule)),
            listOf(event().copy(sessionTagIds = eventIds)), 5_000, tags)
        ids.clear(); schedule.clear(); eventIds.clear()
        assertEquals(setOf(7L), plan.rules.single().tagIds)
        assertEquals(listOf(123L), plan.rules.single().randomAlertScheduledAtMs)
        assertEquals(setOf(7L), plan.effects.single().event.sessionTagIds)
        assertEquals(setOf("Captured tag"), plan.effects.single().tagNames)
    }

    @Test fun runtimeUsesTheCapturedPayloadAfterReservationWithoutChangingOrSavingRules() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val plan = TimeFenceTransitionPolicy.plan(listOf(rule(oneTime = true)), listOf(event()), 5_000, tags)
        var saves = 0
        var backups = 0
        val logs = mutableListOf<String>()
        val vm = controller(context = app, delivery = { true }, save = { saves++ }, backup = { backups++ }, log = { logs += it })
        val newerRules = plan.rules.map { it.copy(message = "Changed after commit") }
        vm.replaceTimeFenceRules(newerRules)
        assertTrue(vm.deliverTimeFenceEffect(plan.effects.single()))
        assertEquals(newerRules, vm.rules())
        assertEquals(0, saves)
        assertEquals(0, backups)
        assertEquals(listOf("ALERT_FIRED"), logs)
        val broadcast = shadowOf(app).broadcastIntents.last { it.action == AlertTaskerBridge.ACTION_ALERT_FIRED }
        assertEquals("net.dinglisch.android.taskerm", broadcast.`package`)
        assertEquals("Captured message", broadcast.getStringExtra("message"))
        assertEquals("Captured session • Captured tag", broadcast.getStringExtra("title"))
        assertArrayEquals(arrayOf("Captured tag"), broadcast.getStringArrayExtra("tags"))
        assertArrayEquals(arrayOf("7"), broadcast.getStringArrayExtra("tag_ids"))
        // Robolectric records a dispatch only, never downstream Tasker execution.
    }

    @Test fun legacyDeclinedDeliveryLeavesOneTimeRuleAvailableForTheNextEvent() {
        var attempts = 0
        var saves = 0
        val vm = controller(delivery = { ++attempts == 2 }, save = { saves++ })
        vm.replaceTimeFenceRules(listOf(rule(oneTime = true)))
        vm.handleTimeFenceEvents(listOf(event(), event(11)), 5_000)
        assertEquals(2, attempts)
        assertEquals(1, saves)
        assertFalse(vm.rules().single().isEnabled)
        assertEquals(5_000L, vm.rules().single().lastFiredAtMs)
    }

    @Test fun legacyDispatchExceptionDoesNotPretendTheRuleWasSavedOrFired() {
        var saves = 0
        val original = listOf(rule(oneTime = true))
        val vm = controller(delivery = { error("synthetic dispatch failure") }, save = { saves++ })
        vm.replaceTimeFenceRules(original)
        try { vm.handleTimeFenceEvents(listOf(event()), 5_000); fail("Dispatch failure must remain visible to the owner") }
        catch (error: IllegalStateException) { assertEquals("synthetic dispatch failure", error.message) }
        assertEquals(original, vm.rules())
        assertEquals(0, saves)
    }

    private fun controller(context: Application? = null, delivery: () -> Boolean,
                           save: () -> Unit = {}, backup: () -> Unit = {}, log: (String) -> Unit = {}) = AlertsCapsuleViewModel(
        hostStateFlow = MutableStateFlow(AlertsHostState(tags = tags, tagLastUsedMsByTagId = emptyMap())),
        runtimeScope = scope, getContext = { context }, resolveSessionStartAtMs = { _, _ -> null },
        getTags = { tags }, getRunningSessions = { emptyList() }, persist = save, persistAsync = save,
        scheduleAutoBackup = backup, logUserEvent = { _, _, _, _, _, _ -> },
        purgeTrashedTimerAlerts = { false },
        restoreTrashedTimerAlert = { error("Unexpected restore") },
        logSystemEvent = { action, _, _, _, _ -> log(action) },
        showNotificationOverride = { _, _, _ -> delivery() }, logDebug = { _, _ -> },
    )
}
