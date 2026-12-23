package com.gernalix.personalhub.sincewhen

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.SinceWhenScreen
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubOpenTarget
import com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CounterSourceLinksTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao get() = PersonalHubDatabase.get(context).sinceWhenCounterDao()

    @Before fun prepare() = resetDatabase()

    @After fun resetDatabase() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun sharedSourcesAreResolvedOncePerAdapterBatch() {
        val adapter = RecordingSourceAdapter()
        runBlocking {
            counter("First counter", "Shared source", 1_000)
            counter("Second counter", "Shared source", 2_000)
            counter("Third counter", "Other source", 3_000)
        }
        showCounters(adapter)
        waitForText("Other source")

        assertEquals(listOf(setOf("Shared source", "Other source")), adapter.requests.toList())
        assertEquals(listOf("Other source", "Shared source"), adapter.targets.sorted())
    }

    @Test fun changingOnlyTheTitleDoesNotReadTheSourceAgain() {
        val adapter = RecordingSourceAdapter()
        val initial = runBlocking { counter("Original counter title", "Linked place", 1_000, mode = CounterModes.COUNTDOWN) }
        showCounters(adapter, mode = CounterModes.COUNTDOWN)
        waitForText("Linked place")
        val edited = "Edited counter title"
        runBlocking { dao.update(initial.copy(title = edited)) }
        waitForText(edited)
        compose.waitForIdle()

        assertEquals(listOf(setOf("Linked place")), adapter.requests.toList())
        assertEquals(listOf("Linked place"), adapter.targets.toList())
    }

    @Test fun replacingASourceHidesTheOldLinkWhileTheNewSourceLoads() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val adapter = RecordingSourceAdapter(beforeSummary = { ids ->
            if ("New source" in ids) {
                started.complete(Unit)
                release.await()
            }
        })
        val initial = runBlocking { counter("Link fixture", "Old source", 1_000) }
        showCounters(adapter)
        waitForText("Old source")
        try {
            runBlocking {
                registerSource("places/place", "New source")
                dao.update(initial.copy(sourceEntityId = "New source"))
            }
            compose.waitUntil(5_000) { started.isCompleted }
            compose.onNodeWithText("Old source", substring = true).assertDoesNotExist()
        } finally {
            release.complete(Unit)
        }
        waitForText("New source")
    }

    @Test fun aSlowFailingAdapterDoesNotDelayAnotherModulesLinks() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = RecordingSourceAdapter("timer", "session", beforeSummary = {
            started.complete(Unit)
            release.await()
            error("Synthetic unavailable source")
        })
        val healthy = RecordingSourceAdapter()
        runBlocking {
            counter("Slow counter", "Unavailable source", 1_000, "timer/session")
            counter("Healthy counter", "Available source", 2_000)
        }
        showCounters(slow, healthy)
        try {
            compose.waitUntil(5_000) { started.isCompleted }
            waitForText("Available source")
        } finally {
            release.complete(Unit)
        }
        compose.onNodeWithText("Unavailable source", substring = true).assertDoesNotExist()
        assertEquals(listOf("Available source"), healthy.targets.toList())
    }

    @Test fun anAdapterBatchFailureOnlyHidesTheSourceThatCannotLoad() {
        val adapter = RecordingSourceAdapter(beforeSummary = { ids ->
            if ("Rejected source" in ids) error("Synthetic invalid source")
        })
        runBlocking {
            counter("Rejected counter", "Rejected source", 1_000)
            counter("Healthy counter", "Healthy source", 2_000)
        }
        showCounters(adapter)
        waitForText("Healthy source")

        compose.onNodeWithText("Rejected source", substring = true).assertDoesNotExist()
        assertEquals(
            listOf(setOf("Rejected source", "Healthy source"), setOf("Healthy source"), setOf("Rejected source")),
            adapter.requests.toList(),
        )
        assertEquals(listOf("Healthy source"), adapter.targets.toList())
    }

    @Test fun returningToTheScreenRefreshesTheLinkedSource() {
        val label = AtomicReference("Original source name")
        val adapter = RecordingSourceAdapter(summaryLabel = { label.get() })
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        runBlocking { counter("Linked counter", "Source identity", 1_000) }
        HubContextRuntime.initialize(context, listOf(adapter))
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme { SinceWhenScreen(onBack = {}) }
            }
        }
        waitForText("Original source name")
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        label.set("Renamed source")
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        waitForText("Renamed source")

        compose.onNodeWithText("Original source name", substring = true).assertDoesNotExist()
        assertEquals(listOf(setOf("Source identity"), setOf("Source identity")), adapter.requests.toList())
    }

    private fun showCounters(vararg adapters: HubEntityAdapter, mode: String = CounterModes.SINCE_WHEN) {
        HubContextRuntime.initialize(context, adapters.toList())
        compose.setContent { MaterialTheme { SinceWhenScreen(onBack = {}, mode = mode) } }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    private suspend fun counter(
        name: String,
        sourceId: String,
        timestamp: Long,
        sourceType: String = "places/place",
        mode: String = CounterModes.SINCE_WHEN,
    ): SinceWhenCounterEntity {
        registerSource(sourceType, sourceId)
        val value = SinceWhenCounterEntity(
            title = name, initialTimestamp = timestamp, createdAt = timestamp,
            canonicalId = UUID.randomUUID().toString(), sourceEntityType = sourceType, sourceEntityId = sourceId, mode = mode,
        )
        return requireNotNull(dao.get(dao.insert(value)))
    }

    private fun registerSource(sourceType: String, sourceId: String) {
        val module = sourceType.substringBefore('/')
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT OR IGNORE INTO hub_entities VALUES(?,?,?,?,?,'TOMBSTONED',1,1)",
            arrayOf(sourceId, sourceType, module, "fixture_$module", sourceId),
        )
    }

    private class RecordingSourceAdapter(
        override val moduleId: String = "places",
        override val entityKind: String = "place",
        private val beforeSummary: suspend (Set<String>) -> Unit = {},
        private val summaryLabel: (String) -> String = { it },
    ) : HubEntityAdapter {
        override val capabilities = emptySet<String>()
        val requests = CopyOnWriteArrayList<Set<String>>()
        val targets = CopyOnWriteArrayList<String>()
        override suspend fun exists(canonicalId: String) = true
        override suspend fun lifecycle(canonicalId: String) = HubEntityLifecycle.ACTIVE
        override suspend fun search(query: String, limit: Int) = emptyList<HubEntitySummary>()
        override suspend fun summaries(canonicalIds: Set<String>): Map<String, HubEntitySummary> {
            requests += canonicalIds
            beforeSummary(canonicalIds)
            return canonicalIds.associateWith { HubEntitySummary(HubEntityRef(moduleId, entityKind, it), summaryLabel(it)) }
        }
        override suspend fun openTarget(canonicalId: String): HubOpenTarget {
            targets += canonicalId
            return HubOpenTarget("personalhub://fixture")
        }
    }
}
