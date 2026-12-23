package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.SubstanceEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.TimeZone

/** Synthetic, append-only fixtures in .qa. Production data and package are never touched. */
@RunWith(AndroidJUnit4::class)
class HistoryAndPatchReviewDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun waitLoaded(count: Int) {
        val expected = context.getString(com.gernalix.personalhub.core.ui.R.string.history_loaded_count, count)
        val counter = hasTestTag("history-loaded-count") and hasText(expected)
        compose.waitUntil(15_000) {
            compose.onAllNodes(counter).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }
    // Activity handoffs may briefly have no Compose root. Keep the bounded wait active
    // until the destination appears; a missing destination still times out and fails.
    private fun waitFor(tag: String) { compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    } }

    @Test fun scopedAndGlobalRecordsFindOldIntakeAndOpenExactCanonicalRegistration() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        val previousZone=TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Copenhagen"))
        try {
            checkIntakeHistory()
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    private fun checkIntakeHistory() {
        val db=PersonalHubDatabase.get(context)
        val suffix=System.nanoTime().toString()
        val label="Sostanza QA $suffix"
        val latest=java.time.Instant.parse("2026-10-07T14:57:28.450Z").toEpochMilli()
        val substance=runBlocking { db.dao().insertSubstance(SubstanceEntity(name=label,canonicalName=label,type="farmaco",stockCurrent=1000.0,stockUnit="mg",dosePerIntake=1.0,doseUnit="mg",dailyFrequency=1,startEpochDay=1)) }
        runBlocking { db.withTransaction {
            repeat(719) { i -> db.dao().insertIntake(IntakeEventEntity(substanceId=substance,timestampMs=latest-i*1000,timestampUtc=latest-i*1000,dose=1.0,doseUnit="mg")) }
            repeat(1100) { i -> MutationEventStore.append(db.openHelper.writableDatabase,MutationEventDraft(
                transactionId="noise-$suffix-$i",module="timer",eventType="timer.session.created",entityType="session",entityId="noise-$i",
                occurredAt=latest+10_000+i,afterJson="{\"title\":\"Later session\"}")) }
        } }
        assertEquals(50,HistoryQueryCapsule.records(db.openHelper.readableDatabase,HistoryQueryCapsule.Filter(modules=setOf("substances"),query=label)).groups.size)
        val latestRow=runBlocking { db.dao().lastIntakeFor(substance) }!!
        assertEquals(latest, latestRow.timestampUtc)
        val recordTag = "history-row-record:${latestRow.canonicalId}"
        val device = androidx.test.uiautomator.UiDevice.getInstance(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation())
        fun checkIntakeEditor() {
            compose.onNodeWithTag("history-results").performScrollToNode(hasTestTag(recordTag))
            // Tap the entry body, away from the separate Details action.
            compose.onNodeWithTag(recordTag).assertIsDisplayed().performTouchInput {
                click(androidx.compose.ui.geometry.Offset(24f, center.y))
            }
            waitFor("intake-editor-time")
            compose.onNodeWithTag("intake-editor-time").assertTextContains("2026-10-07 16:57")
            compose.onNodeWithTag("intake-editor-dose").assertTextContains("1")
            compose.onNodeWithText(context.getString(com.gernalix.sostanze.R.string.cancel)).performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(latestRow, runBlocking { db.dao().intakeById(latestRow.id) })
            device.pressBack()
        }
        initializeHubContextRuntime(context)
        val scopedUri=HubDeepLinkContract.searchUri(modules=listOf("substances"),scopeModuleId="substances",query=label)
        val scenario=ActivityScenario.launch<HubDeepLinkActivity>(Intent(context,HubDeepLinkActivity::class.java).setData(scopedUri))
        try {
            waitFor("history-mode-records")
            compose.onNodeWithTag("history-module-filter").assertDoesNotExist()
            compose.onNodeWithTag("history-mode-records").performClick()
            waitLoaded(50)
            compose.onNodeWithTag("history-results").performScrollToNode(hasTestTag("history-more"))
            val pageStartedAt = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("history-more").performClick()
            waitLoaded(100)
            val pageMs = SystemClock.elapsedRealtime() - pageStartedAt
            Log.i("PHHistoryUpgradeQa", "load_more_50_to_100_ms=$pageMs")
            assertTrue("History load-more regression: ${pageMs}ms", pageMs < 12_000L)
            scenario.recreate()
            waitFor("history-mode-records")
            // The retained History session keeps the selected mode and both pages.
            compose.onNodeWithTag("history-mode-records").assertIsSelected()
            waitLoaded(100)
            compose.onNodeWithTag("history-undo").assertDoesNotExist()
            checkIntakeEditor()
            val target=runBlocking { com.gernalix.personalhub.core.hubcontext.HubContextRuntime.adapter("substances","intake").openTarget(latestRow.canonicalId) }!!
            assertEquals(latestRow.canonicalId,android.net.Uri.parse(target.uri).getQueryParameter("intakeId"))
        } finally { scenario.close() }
        val globalScenario=ActivityScenario.launch<HubDeepLinkActivity>(Intent(context,HubDeepLinkActivity::class.java).setData(HubDeepLinkContract.searchUri(query=label)))
        try {
            waitFor("history-mode-records")
            compose.onNodeWithTag("history-module-filter").assertExists()
            compose.onNodeWithTag("history-mode-records").performClick()
            waitLoaded(50)
            compose.onAllNodes(hasText(label,substring=true)).onFirst().assertExists()
            checkIntakeEditor()
        } finally { globalScenario.close() }
        val global=HistoryQueryCapsule.records(db.openHelper.readableDatabase,HistoryQueryCapsule.Filter(query=label))
        val scoped=HistoryQueryCapsule.records(db.openHelper.readableDatabase,HistoryQueryCapsule.Filter(modules=setOf("substances"),query=label))
        assertEquals(global.groups,scoped.groups)
        val seen=mutableSetOf<String>()
        var cursor: HistoryQueryCapsule.Cursor?=null
        do {
            val page=HistoryQueryCapsule.records(db.openHelper.readableDatabase,HistoryQueryCapsule.Filter(query=label),cursor)
            page.groups.forEach { assertTrue(seen.add(it.groupId)) }
            cursor=page.next
        } while(cursor!=null)
        assertEquals(719,seen.size)
    }

    @Test fun supportedUndoRestoresSyntheticPlaceAndRecordsCompensation() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val db=PersonalHubDatabase.get(context)
        val sql=db.openHelper.writableDatabase
        val id=java.util.UUID.randomUUID().toString()
        val label="Undo place QA ${System.nanoTime()}"
        sql.execSQL("INSERT INTO places(uuid,nickname,address,lat,lon,radius_m,notes,source_app,created_at,updated_at,archived,first_check_in_at_place) VALUES(?,?,NULL,NULL,NULL,NULL,NULL,'test',1,1,0,NULL)",arrayOf(id,label))
        sql.execSQL("UPDATE places SET nickname=?,updated_at=2 WHERE uuid=?",arrayOf("$label updated",id))
        val activity=runBlocking { db.activityDao().page("places",1,null,null,50).first { it.entityId==id && it.action=="place_updated" } }
        val group=requireNotNull(activity.groupId)
        assertEquals(1,MutationEventStore.byTransaction(sql,group).size)
        assertEquals(com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget.Activity(activity.id),
            com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver.resolve(sql,group))
        assertEquals(1,HistoryQueryCapsule.page(sql,HistoryQueryCapsule.Filter(modules=setOf("places"),query="$label updated")).groups.size)
        initializeHubContextRuntime(context)
        val scenario=ActivityScenario.launch<HubDeepLinkActivity>(Intent(context,HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.searchUri(modules=listOf("places"),scopeModuleId="places",query="$label updated")))
        try {
            waitFor("history-mode-mutations")
            compose.onNodeWithTag("history-mode-mutations").performClick()
            waitLoaded(1)
            val ready = hasTestTag("history-undo") and hasText(context.getString(R.string.activity_undo)) and isEnabled()
            compose.waitUntil(15_000) { compose.onAllNodes(ready).fetchSemanticsNodes().size == 1 }
            compose.onNode(ready).performClick()
            compose.waitUntil(15_000) { sql.query("SELECT nickname FROM places WHERE uuid=?",arrayOf(id)).use { it.moveToFirst() && it.getString(0)==label } }
            val original=runBlocking { db.activityDao().byId(activity.id) }!!
            assertEquals(com.gernalix.personalhub.core.database.HubActivityStatus.REVERTED,original.status)
            assertNotNull(original.revertedAt)
            assertTrue(runBlocking { db.activityDao().page("places",1,null,null,50).any { it.revertsActivityId==activity.id && !it.reversible } })
        } finally { scenario.close() }
    }

}
