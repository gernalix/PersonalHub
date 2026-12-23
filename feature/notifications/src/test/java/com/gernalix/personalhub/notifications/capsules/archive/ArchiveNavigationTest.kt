package com.gernalix.personalhub.notifications.capsules.archive

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.notifications.R
import com.gernalix.personalhub.notifications.api.NotificationsRoute
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ArchiveNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: ArchiveStore

    @Before fun prepareArchive() {
        closeArchive()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        CollectorContinuity.preferences(context).edit().clear().commit()
        store = ArchiveStore.get(context)
    }

    @After fun closeArchive() {
        val field = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? ArchiveStore)?.close()
        field.set(null, null)
    }

    @Test fun dismissedEventStaysClosedOnReturnAndTheSameLinkCanOpenItAgain() {
        val intent = NotificationsRoute.eventIntent(context, append("initial notice"))
        Robolectric.buildActivity(NotificationsActivity::class.java, intent).setup().use { activity ->
            val detail = context.getString(R.string.event_detail)
            waitForText(detail)
            compose.onNodeWithText(context.getString(R.string.close)).performClick()
            compose.onNodeWithText(context.getString(R.string.conversations_title)).performClick()
            waitForText(context.getString(R.string.conversations_limits))
            compose.onNodeWithText(context.getString(R.string.back)).performClick()
            waitForText(context.getString(R.string.archive_limits))
            compose.onNodeWithText(detail).assertDoesNotExist()

            compose.onNodeWithText(context.getString(R.string.conversations_title)).performClick()
            waitForText(context.getString(R.string.conversations_limits))
            compose.runOnIdle { activity.newIntent(intent) }
            waitForText(detail)
        }
    }

    @Test fun missingEventIsReportedEvenAfterTheArchiveSuccessfullyRefreshes() {
        val intent = NotificationsRoute.eventIntent(context, Long.MAX_VALUE)
        Robolectric.buildActivity(NotificationsActivity::class.java, intent).setup().use {
            val error = context.getString(R.string.archive_error)
            waitForText(error)
            append("notification after missing request")
            // The archive header scrolls with the records on a compact display.
            val archive = compose.onNode(hasScrollToIndexAction())
            compose.waitUntil(5_000) {
                runCatching { archive.performScrollToNode(hasText("notification after missing request")) }.isSuccess
            }
            compose.onNodeWithText("notification after missing request").assertExists()
            archive.performScrollToNode(hasText(error))
            compose.onNodeWithText(error).assertExists()
            compose.onNodeWithText(context.getString(R.string.event_detail)).assertDoesNotExist()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun tappingARepeatedNameOpensItsNotificationsAndKeepsTheWholeNameTogether() {
        append("Victoria Gonzales sent the sketches")
        append("A new message from Victoria Gonzales")
        Robolectric.buildActivity(NotificationsActivity::class.java).setup().use {
            val archive = compose.onNode(hasScrollToIndexAction())
            compose.waitUntil(7_000) {
                runCatching { archive.performScrollToNode(hasText("A new message", substring = true)) }.isSuccess
            }
            val marked = "A new message from Victoria\u00a0Gonzales"
            waitForText(marked)
            val text = compose.onNodeWithText(marked, useUnmergedTree = true).performScrollTo()
            val results = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            val first = marked.indexOf("Victoria")
            assertEquals(layout.getLineForOffset(first), layout.getLineForOffset(marked.lastIndex))
            text.assertIsDisplayed()
            check(layout.layoutInput.text.getLinkAnnotations(first, first + 2).size == 1)
            val bounds = layout.getBoundingBox(first + 2)
            check(bounds.width > 0) { "A real glyph rectangle is required for this tap" }
            text.performTouchInput { click(bounds.center) }
            waitForText("Victoria Gonzales")
            waitForText("Victoria Gonzales sent the sketches")
            waitForText("A new message from Victoria Gonzales")
            compose.onNodeWithText(context.getString(R.string.event_detail)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.close)).performClick()
            waitForText(marked)
        }
    }

    private fun append(text: String): Long = store.append(
        JSONObject().put("key", text).put("package", "fixture.app")
            .put("captured", "2026-11-19T10:00:00Z").put("text", text),
        "POSTED",
    )

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
