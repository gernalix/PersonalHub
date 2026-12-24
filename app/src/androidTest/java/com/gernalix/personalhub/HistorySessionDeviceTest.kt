package com.gernalix.personalhub

import android.os.Build
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.core.ui.HubTheme
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Actual detach/reattach of the shared global/module screen, with synthetic QA data only. */
class HistorySessionDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun isolatedEmulatorOnly() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        // Establish a quiescent baseline *before* inserting the test rows. A real
        // startup mutation also invalidates the search and must not be suppressed.
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
        val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
        var generation = -1L
        var since = android.os.SystemClock.elapsedRealtime()
        compose.waitUntil(30_000) {
            val current = db.query("SELECT generation FROM hub_generation WHERE id=1").use {
                check(it.moveToFirst())
                it.getLong(0)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (current != generation) {
                generation = current
                since = now
            }
            now - since >= 2_500
        }
    }

    @Test fun globalReopenReusesTheSearchAndARealMutationInvalidatesIt() = exercise(null, false)
    @Test fun moduleReopenRetainsTwoExplicitPagesAndScrollWithoutRequerying() = exercise("people", true)
    @Test fun globalReopenRetainsTwoExplicitPagesAfterMutation() = exercise(null, true)
    @Test fun globalReopenJoinsThePendingPageInsteadOfStartingAnotherRead() = pendingReopen(null)
    @Test fun moduleReopenJoinsThePendingPageInsteadOfStartingAnotherRead() = pendingReopen("people")

    private fun pendingReopen(scope: String?) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context, Runnable {
                    if (first.compareAndSet(true, false)) {
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS)) { "QA page gate was not released" }
                    }
                    block.run()
                })
            }
        }
        try {
            val label = "Pending" + UUID.randomUUID().toString().replace("-", "")
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.beginTransaction()
            try {
                repeat(65) { index -> append(label, "$label-$index", System.currentTimeMillis() + index) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val holder = AtomicReference<HistorySearchSessions>()
            compose.setContent {
                val factory = remember { object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = HistorySearchSessions(dispatcher) as T
                } }
                val sessions: HistorySearchSessions = viewModel(factory = factory)
                SideEffect { holder.set(sessions) }
                var open by remember { mutableStateOf(true) }
                HubTheme {
                    if (open) HubHistorySearchScreen(onBack = { open = false }, scopeModuleId = scope, initialQuery = label)
                    else Button(onClick = { open = true }, modifier = Modifier.testTag("reopen-history")) { Text("Reopen") }
                }
            }
            compose.waitUntil(15_000) { entered.count == 0L && holder.get() != null }
            lateinit var session: HistorySearchSession
            compose.runOnIdle {
                session = holder.get().session(HistorySessionRoute(DatabaseProfiles.activeProfileId(context), scope,
                    null, emptyList(), label, null, null, null, null, context.resources.configuration.locales.toLanguageTags()),
                    emptyList(), "", "")
            }
            assertNull(session.loadedRequest)
            val checks = session.revisionChecks
            compose.onNodeWithText(context.getString(R.string.activity_back)).performClick()
            compose.onNodeWithTag("reopen-history").performClick()
            compose.waitUntil(5_000) { session.revisionChecks > checks }
            release.countDown()
            compose.waitUntil(15_000) { session.loadedRequest != null && session.entries.value.size == 50 }
            assertEquals("Reopening must share the retained worker", 1, session.fullLoads)
            assertNotNull(session.nextPage.value)
            compose.onNodeWithTag("history-query").assertTextContains(label)
        } finally { release.countDown() }
    }

    private fun exercise(scope: String?, loadMore: Boolean) {
        val label = "Retained" + UUID.randomUUID().toString().replace("-", "")
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            repeat(125) { index -> append(label, "$label-$index", now + index) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val holder = AtomicReference<HistorySearchSessions>()
        compose.setContent {
            val sessions: HistorySearchSessions = viewModel()
            SideEffect { holder.set(sessions) }
            var open by remember { mutableStateOf(true) }
            HubTheme {
                if (open) HubHistorySearchScreen(onBack = { open = false }, scopeModuleId = scope, initialQuery = label)
                else Button(onClick = { open = true }, modifier = Modifier.testTag("reopen-history")) { Text("Reopen") }
            }
        }
        compose.waitUntil(15_000) { holder.get() != null }
        lateinit var session: HistorySearchSession
        compose.runOnIdle {
            session = holder.get().session(HistorySessionRoute(DatabaseProfiles.activeProfileId(context), scope,
                null, emptyList(), label, null, null, null, null, context.resources.configuration.locales.toLanguageTags()),
                emptyList(), "", "")
        }
        compose.waitUntil(15_000) { session.loadedRequest != null && session.entries.value.size == 50 }
        assertEquals(1, session.fullLoads)
        assertNotNull(session.nextPage.value)
        if (loadMore) {
            compose.onNodeWithTag("history-results").performScrollToNode(hasTestTag("history-more"))
            compose.onNodeWithTag("history-more").performClick()
            compose.waitUntil(10_000) { session.entries.value.size == 100 }
            assertEquals(2, session.fullLoads)
            compose.onNodeWithTag("history-results").performScrollToIndex(65)
            compose.waitUntil(5_000) { session.listState.firstVisibleItemIndex == 65 }
        }
        val loads = session.fullLoads
        val checks = session.revisionChecks
        val scroll = session.listState.firstVisibleItemIndex
        compose.onNodeWithText(context.getString(R.string.activity_back)).performClick()
        compose.onNodeWithTag("reopen-history").performClick()
        compose.waitUntil(5_000) { session.revisionChecks > checks }
        compose.waitForIdle()
        assertEquals(loads, session.fullLoads)
        assertEquals(if (loadMore) 100 else 50, session.entries.value.size)
        assertEquals(scroll, session.listState.firstVisibleItemIndex)
        compose.onNodeWithTag("history-query").assertTextContains(label)
        compose.onNodeWithText(context.getString(R.string.activity_back)).performClick()
        append(label, "$label-new", now + 1000)
        compose.onNodeWithTag("reopen-history").performClick()
        compose.waitUntil(10_000) { session.entries.value.firstOrNull()?.semanticTransactionId == "$label-new" }
        val expectedCount = if (loadMore) 100 else 50
        assertEquals(expectedCount, session.entries.value.size)
        assertEquals(expectedCount, session.entries.value.map { it.id }.toSet().size)
        assertEquals(loads + if (loadMore) 2 else 1, session.fullLoads)
        assertNotNull(session.nextPage.value)
    }

    private fun append(label: String, group: String, at: Long) {
        MutationEventStore.append(PersonalHubDatabase.get(context).openHelper.writableDatabase,
            MutationEventDraft(transactionId = group, module = "people", eventType = "people.person.created",
                entityType = "person", entityId = group, occurredAt = at,
                afterJson = JSONObject().put("name", label).toString()))
    }
}
