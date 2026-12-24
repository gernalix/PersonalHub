package com.gernalix.personalhub

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.multitimetracker.TimeFenceTimerScheduler
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.model.TimeFenceScope
import com.example.multitimetracker.model.TimeFenceTrigger
import com.example.multitimetracker.persistence.SnapshotSqlite
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.ResourceHubAdapter
import com.gernalix.personalhub.core.hubcontext.WorkflowyHubBridge
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run prepare, kill the background .qa process, wait for its alarm, then run verify. */
@RunWith(AndroidJUnit4::class)
class WorkflowyRandomRestartQaDeviceTest {
    private val url get() = if (WorkflowyEmulatorFixture.offline(qaContext()))
        WorkflowyEmulatorFixture.URL else "https://workflowy.com/#/59d823cea257"
    private val message = "QA-TIMER-RANDOM-RESTART"
    private val prefsName = "qa_workflowy_random_restart"

    @Test fun prepare() = runBlocking {
        val context = qaContext()
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        check(!prefs.contains("rule_id")) { "Previous random restart QA fixture needs cleanup" }
        assertTrue("Exact alarm permission is required for this QA", TimeFenceTimerScheduler.canScheduleExactAlarms(context))
        val previousGate = WorkflowyIntegrationSettings.isEnabled(context)
        val ruleId = UUID.randomUUID().mostSignificantBits ushr 1
        val identity = "qa-workflowy-random-$ruleId"
        val fireAt = System.currentTimeMillis() + 45_000L
        prefs.edit().putLong("rule_id", ruleId).putString("identity", identity)
            .putLong("fire_at", fireAt).putBoolean("previous_gate", previousGate).commit()
        try {
            updateWorkflowyRandomQaRules(context) { rules ->
                rules + TimeFenceRule(
                    id = ruleId, message = message, trigger = TimeFenceTrigger.ON_START,
                    scope = TimeFenceScope.ALWAYS, tagIds = emptySet(), randomAlertsEnabled = true,
                    randomAlertsCount = 1, randomAlertIdentity = identity, randomAlertScheduledAtMs = listOf(fireAt),
                )
            }
            val canonicalId = CanonicalIdentityCapsule(context).canonicalId("snapshot.timeFenceRules", ruleId)
            val anchor = HubEntityRef("timer", "alert", canonicalId)
            prefs.edit().putString("anchor_id", canonicalId).commit()
            WorkflowyIntegrationSettings.setEnabled(context, true)
            val resource = WorkflowyHubBridge.attachUrl(context, anchor, url)
            prefs.edit().putString("resource_id", resource.ref.canonicalId).commit()
            TimeFenceTimerScheduler.scheduleRandomAlert(context, identity, fireAt, ruleId)
            assertEquals(url, WorkflowyHubBridge.notificationUrl(context, anchor))
        } catch (failure: Throwable) {
            runCatching { cleanup(context) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    @Test fun verifyAndCleanup() = runBlocking {
        val context = qaContext()
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        check(prefs.contains("rule_id")) { "Random restart QA fixture was not prepared" }
        val canonicalId = requireNotNull(prefs.getString("anchor_id", null))
        val fireAt = prefs.getLong("fire_at", -1L)
        val identity = requireNotNull(prefs.getString("identity", null))
        val notificationId = identity.hashCode() xor fireAt.hashCode()
        val manager = context.getSystemService(NotificationManager::class.java)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        try {
            assertTrue("Scheduled random alert did not fire after process restart",
                manager.activeNotifications.any { it.id == notificationId &&
                    it.notification.extras.getCharSequence("android.text").toString() == message })
            assertEquals(url, WorkflowyHubBridge.notificationUrl(
                context, HubEntityRef("timer", "alert", canonicalId)))
            device.openNotification()
            val row = device.wait(Until.findObject(By.text(message)), 10_000)
            assertNotNull("Random alert notification row is missing", row)
            row!!.visibleBounds.let { device.click(it.centerX(), it.centerY()) }
            assertTrue("Random alert tap did not open Workflowy",
                WorkflowyEmulatorFixture.received(context, device, WorkflowyEmulatorFixture.offline(context)))
        } finally {
            cleanup(context)
            device.pressHome()
        }
    }

    @Test fun cleanupFixture() = runBlocking { cleanup(qaContext()) }

    private suspend fun cleanup(context: Context) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        if (!prefs.contains("rule_id")) return
        val ruleId = prefs.getLong("rule_id", -1L)
        val fireAt = prefs.getLong("fire_at", -1L)
        val identity = prefs.getString("identity", null)
        val previousGate = prefs.getBoolean("previous_gate", false)
        val resourceId = prefs.getString("resource_id", null)
        try {
            WorkflowyIntegrationSettings.setEnabled(context, true)
            if (identity != null) {
                TimeFenceTimerScheduler.cancelRandomAlert(context, identity, fireAt)
                val manager = context.getSystemService(NotificationManager::class.java)
                val id = identity.hashCode() xor fireAt.hashCode()
                manager.activeNotifications.filter {
                    it.id == id && (it.notification.extras.getCharSequence("android.text").toString() == message ||
                        it.notification.extras.getString("android.title") == message)
                }.forEach { manager.cancel(it.tag, it.id) }
            }
            val anchor = HubEntityRef("timer", "alert", prefs.getString("anchor_id", null) ?: ruleId.toString())
            HubContextRuntime.contexts(anchor).forEach { HubContextRuntime.deleteContext(it.context.id) }
            if (resourceId != null) {
                (HubContextRuntime.adapter("hub", "resource") as ResourceHubAdapter).delete(resourceId)
            }
            removeWorkflowyRandomQaRule(context, ruleId)
            prefs.edit().clear().commit()
        } finally {
            WorkflowyIntegrationSettings.setEnabled(context, previousGate)
        }
    }

    private fun qaContext(): Context = ApplicationProvider.getApplicationContext<Context>().also {
        check(it.packageName.endsWith(".qa"))
    }
}

internal fun removeWorkflowyRandomQaRule(context: Context, ruleId: Long) {
    updateWorkflowyRandomQaRules(context) { rules ->
        if (rules.size == 1 && rules.single().id == ruleId) {
            // The snapshot guard requires a tombstone when this is the sole rule.
            listOf(rules.single().copy(isDeleted = true, randomAlertScheduledAtMs = emptyList()))
        } else {
            rules.filterNot { it.id == ruleId }
        }
    }
}

@OptIn(CapsuleWriteApi::class)
internal fun updateWorkflowyRandomQaRules(context: Context, edit: (List<TimeFenceRule>) -> List<TimeFenceRule>) =
    DatabaseGate.access {
        check(context.packageName.endsWith(".qa"))
        val snapshot = SnapshotStore.load(context) ?: run {
            check(!SnapshotSqlite.hasSnapshot(context)) { "Existing Timer snapshot could not be read" }
            SnapshotStore.Snapshot(
                tasks = emptyList(), tags = emptyList(), closedSessions = emptyList(), tagSessions = emptyList(),
                installAtMs = System.currentTimeMillis(), appUsageMs = 0, activeSessionStart = emptyMap(),
                activeTagStart = emptyList(), tagParents = emptyList(),
            )
        }
        val revised = edit(snapshot.timeFenceRules)
        if (revised == snapshot.timeFenceRules) return@access
        SnapshotStore.save(
            context, snapshot.tasks, snapshot.tags, snapshot.closedSessions, snapshot.tagSessions,
            lifePeriods = snapshot.lifePeriods, timeFenceRules = revised,
            installAtMs = snapshot.installAtMs, appUsageMs = snapshot.appUsageMs,
            activeSessionStart = snapshot.activeSessionStart, activeTagStart = snapshot.activeTagStart,
            tagParents = snapshot.tagParents, chains = snapshot.chains, activeChainRun = snapshot.activeChainRun,
            chronologySessions = snapshot.chronologySessions, runningSessions = snapshot.runningSessions,
        )
    }
