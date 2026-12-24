package com.gernalix.personalhub.sincewhen

import android.app.Application
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.R
import com.gernalix.personalhub.SinceWhenScreen
import com.gernalix.personalhub.deleteSinceWhenCounter
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.gernalix.personalhub.core.ui.HubTheme
import com.gernalix.personalhub.hub.SinceWhenCounterHubAdapter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CounterDeletionTest {
    private val compose = createComposeRule()
    // The screen collects Room flows. Tear it down before closing the singleton
    // and removing the database and its WAL, including when an assertion fails.
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun after() = cleanUp()
    }).around(compose)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = PersonalHubDatabase.get(context)
    private val dao get() = db.sinceWhenCounterDao()

    @Before fun setUp() {
        cleanUp()
        HubContextRuntime.initialize(context, listOf(SinceWhenCounterHubAdapter(context)))
    }

    private fun cleanUp() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun aDelayedDeleteCannotRemoveAConcurrentlyEditedCounter() {
        val original = runBlocking { counter("Original counter") }
        showCounters()
        waitForText(original.title)
        val staleClick = requireNotNull(deleteButton().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val replacement = original.copy(title = "Updated elsewhere", description = "Preserve this edit")
        compose.runOnIdle {
            // Commit the edit before the click, within the same UI turn as the stale card.
            runBlocking { dao.update(replacement) }
            staleClick()
        }
        compose.waitUntil(5_000) {
            hasFeedback() || runBlocking { dao.get(original.id) == null }
        }

        assertEquals(replacement, runBlocking { dao.get(original.id) })
        waitForText(context.getString(R.string.since_when_delete_changed))
    }

    @Test fun aSnapshotFromAnotherDatabaseCannotDeleteACounterWithTheSameLocalId() = runBlocking {
        val current = counter("Current counter", CounterModes.COUNTDOWN)
        val filename = "counter-deletion-before-restore.db"
        context.deleteDatabase(filename)
        val previousDatabase = PersonalHubDatabase.openTemporary(context, filename)
        try {
            val previousDao = previousDatabase.sinceWhenCounterDao()
            val id = previousDao.insert(current.copy(canonicalId = "", title = "Previous counter"))
            val previous = requireNotNull(previousDao.get(id))
            assertEquals(current.id, previous.id)
            assertNotEquals(current.canonicalId, previous.canonicalId)

            assertFalse(deleteSinceWhenCounter(db, previous))
            assertEquals(current, dao.get(current.id))
        } finally {
            previousDatabase.close()
            context.deleteDatabase(filename)
        }
    }

    @Test fun deletionAndRestorationPreserveTheCounterContextAndTags() {
        val original = runBlocking { counter("Linked counter") }
        val neighbor = runBlocking { counter("Related countdown", CounterModes.COUNTDOWN) }
        val ref = original.ref()
        val neighborRef = neighbor.ref()
        val tags = SharedTagEngine(db)
        val tag = runBlocking {
            val tag = tags.getOrCreate(HubTagNamespaces.SINCE_WHEN, "Keep this tag")
            tags.assign(ref, listOf(tag.id))
            HubContextRuntime.createContext(listOf(ref to "counter", neighborRef to "related"))
            tag
        }
        showCounters()
        waitForText(original.title)
        deleteButton().performClick()
        compose.waitUntil(5_000) { runBlocking { dao.get(original.id) == null } }

        runBlocking {
            assertEquals(HubEntityLifecycle.DELETED, linkedCounter(neighborRef, ref).lifecycle)
            assertEquals(listOf(tag.id), tags.tags(ref).map { it.id })
            dao.insert(original)
            val restored = linkedCounter(neighborRef, ref)
            assertEquals(HubEntityLifecycle.ACTIVE, restored.lifecycle)
            assertEquals(original.title, restored.label)
            assertEquals(listOf(tag.id), tags.tags(ref).map { it.id })
        }
        waitForText(original.title)
    }

    @Test fun aWriteFailureKeepsTheCounterAndAllowsRetry() {
        val original = runBlocking { counter("Retryable counter") }
        val sql = db.openHelper.writableDatabase
        sql.execSQL(
            "CREATE TRIGGER reject_fixture_counter_delete AFTER DELETE ON since_when_counters " +
                "BEGIN SELECT RAISE(ABORT, 'Synthetic deletion failure'); END",
        )
        showCounters()
        waitForText(original.title)
        try {
            deleteButton().performClick()
            waitForText(context.getString(R.string.since_when_delete_failed))
            assertEquals(original, runBlocking { dao.get(original.id) })
        } finally {
            sql.execSQL("DROP TRIGGER reject_fixture_counter_delete")
        }
        compose.waitUntil(5_000) { isEnabled().matches(deleteButton().fetchSemanticsNode()) }
        deleteButton().performClick()
        compose.waitUntil(5_000) { runBlocking { dao.get(original.id) == null } }
    }

    private fun showCounters() {
        compose.setContent { HubTheme { SinceWhenScreen(onBack = {}) } }
    }

    private fun deleteButton() = compose.onNodeWithContentDescription(context.getString(R.string.since_when_delete))

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun hasFeedback() = compose.onAllNodes(hasTestTag("hub-feedback-toast")).fetchSemanticsNodes().isNotEmpty()

    private suspend fun linkedCounter(anchor: HubEntityRef, target: HubEntityRef) =
        HubContextRuntime.contexts(anchor).single().members.single { it.ref == target }

    private fun SinceWhenCounterEntity.ref() = HubEntityRef("since_when", "counter", canonicalId)

    private suspend fun counter(title: String, mode: String = CounterModes.SINCE_WHEN): SinceWhenCounterEntity {
        val row = SinceWhenCounterEntity(title = title, initialTimestamp = 1_000, createdAt = 1_000, mode = mode)
        return requireNotNull(dao.get(dao.insert(row)))
    }
}
