package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.notifications.R
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class ConversationsScreenTest {
    private val compose = createComposeRule()

    // Dispose the screen and its query effects before closing their archive.
    @get:Rule val screen = RuleChain.outerRule(object : ExternalResource() {
        override fun after() = closeArchive()
    }).around(compose)

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val error: String get() = context.getString(R.string.archive_error)
    private lateinit var archive: ArchiveStore

    @Before fun prepareArchive() {
        closeArchive()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        archive = ArchiveStore.get(context)
        val messages = listOf("initial result", "obsolete result", "current result").map { text ->
            JSONObject().put("text", text).put("timestamp", "2026-11-19T10:00:00Z")
                .put("sender", JSONObject().put("key", "fixture-sender").put("name", "Fixture sender"))
        }
        val snapshot = JSONObject().put("package", "fixture.app").put("key", "fixture-key")
            .put("title", "Fixture conversation").put("shortcut", "fixture-thread")
            .put("captured", "2026-11-19T10:00:00Z").put("messaging", true).put("messages", JSONArray(messages))
        archive.append(snapshot, "POSTED")
        archive.normalizePending()
    }

    private fun closeArchive() {
        val singleton = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (singleton.get(null) as? ArchiveStore)?.close()
        singleton.set(null, null)
    }

    @Test fun replacingAnInFlightSearchDoesNotReportAnArchiveFailure() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pauseObsoleteSearch = AtomicBoolean(false)
        val db = archive.writableDatabase
        db.setCustomScalarFunction("wait_for_test_search") { value ->
            if (value == "obsolete result" && pauseObsoleteSearch.compareAndSet(true, false)) {
                started.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
            }
            value
        }
        db.execSQL("""CREATE TEMP VIEW messages AS
            SELECT id, conversation, identity, signature, occurrence, wait_for_test_search(text) AS text,
            time, confidence, partial, revision_of FROM main.messages""")
        try {
            openWithInitialSearch()
            pauseObsoleteSearch.set(true)
            setFilter(R.string.search, "obsolete")
            compose.waitUntil(5_000) { started.count == 0L }
            compose.onNodeWithText("initial result").assertDoesNotExist()
            setFilter(R.string.search, "current")
            compose.waitForIdle()
        } finally {
            finish.countDown()
        }
        waitForText("current result")
        compose.onNodeWithText("obsolete result").assertDoesNotExist()
        compose.onNodeWithText(error).assertDoesNotExist()
    }

    @Test fun archiveRefreshRestoresTheRequestedDepthWithCurrentCursors() = runBlocking {
        val state = ArchivePageState<Int, Int>()
        var archiveRows = listOf(10, 9, 8, 7, 6)
        val cursors = mutableListOf<Int?>()
        fun page(before: Int?): ArchiveQueryPage<Int, Int> {
            cursors += before
            val start = if (before == null) 0 else archiveRows.indexOf(before) + 1
            val rows = archiveRows.drop(start).take(2)
            val hasNext = archiveRows.size > start + rows.size
            return ArchiveQueryPage(rows, if (hasNext) rows.last() else null)
        }

        state.refresh(1, { it }, ::page)
        state.requestMore()
        state.requestMore()
        state.refresh(1, { it }, ::page)
        assertEquals(listOf(10, 9, 8, 7), state.rows)
        assertEquals(listOf(null, 9), cursors)

        cursors.clear()
        archiveRows = listOf(11) + archiveRows
        state.refresh(2, { it }, ::page)
        assertEquals(listOf(11, 10, 9, 8), state.rows)
        assertEquals(listOf(null, 10), cursors)
        assertTrue(state.hasMore)
    }

    @Test fun archiveRefreshFinishesInFlightReadAndUsesLatestQueuedRevision() {
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val revisions = ConcurrentLinkedQueue<Long>()
        val revision = mutableLongStateOf(1L)
        val pages = ArchivePageState<Long, Long>()
        try {
            compose.setContent {
                val current = revision.longValue
                LoadArchivePages(pages, current, { it }) {
                    revisions.add(current)
                    if (current == 1L) {
                        firstRead.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    ArchiveQueryPage(listOf(current), null)
                }
                Text(pages.rows.joinToString(prefix = "Revision "))
            }
            compose.waitUntil(5_000) { firstRead.count == 0L }
            compose.runOnIdle { revision.longValue = 2L }
            compose.waitForIdle()
            compose.runOnIdle { revision.longValue = 3L }
            compose.waitForIdle()
            assertEquals(listOf(1L), revisions.toList())
        } finally {
            release.countDown()
        }
        waitForText("Revision 3")
        assertEquals(listOf(1L, 3L), revisions.toList())
    }

    @Test fun successfulMessageQueryClearsThePreviousFilterError() {
        openWithInitialSearch()
        setFilter(R.string.date_from, "invalid")
        waitForText(error)
        // The restored result must come from the corrected filter, not the initial page.
        compose.onNodeWithText("initial result").assertDoesNotExist()
        setFilter(R.string.date_from, "2026-11-18")
        // A new date creates fresh page state before the asynchronous query returns.
        waitForText("initial result")
        compose.onNodeWithText(error).assertDoesNotExist()
        compose.onNodeWithText("initial result").assertExists()
    }

    @Test fun successfulSearchKeepsAnIndependentNormalizationErrorVisible() {
        openWithInitialSearch()
        archive.writableDatabase.execSQL("""CREATE TRIGGER reject_normalization BEFORE UPDATE ON normalization_state
            BEGIN SELECT RAISE(ABORT, 'fixture failure'); END""")
        archive.append(archive.query().single().snapshot, "POSTED")
        waitForText(error)
        setFilter(R.string.search, "current")
        waitForText("current result")
        compose.onNodeWithText(error).assertExists()
    }

    private fun openWithInitialSearch() {
        compose.setContent { MaterialTheme { ConversationsScreen(onBack = {}) } }
        waitForText("Fixture conversation")
        setFilter(R.string.search, "initial")
        waitForText("initial result")
    }

    private fun setFilter(label: Int, value: String) {
        // Exercise the real filter without requesting keyboard focus while the archive recomposes.
        compose.onNode(hasSetTextAction() and hasText(context.getString(label)))
            .performSemanticsAction(SemanticsActions.SetText) { check(it(AnnotatedString(value))) }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
