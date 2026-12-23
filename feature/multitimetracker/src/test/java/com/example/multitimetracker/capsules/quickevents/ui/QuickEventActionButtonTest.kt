package com.example.multitimetracker.capsules.quickevents.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-w390dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickEventActionButtonTest {
    @get:Rule val compose = createComposeRule()

    @Test fun templatePressRecordsAndTheMenuOpensTheMatchingEvents() = checkButton(macro = false)
    @Test fun macroPressRecordsAndTheMenuOpensTheMatchingEvents() = checkButton(macro = true)

    private fun checkButton(macro: Boolean) {
        val name = if (macro) "Studio morning" else "Design review"
        val owner = HubEntityRef("timer", if (macro) "quick_event_macro" else "quick_event_template", "button")
        val tag = HubValue("tag", "studio", HubEntityRef("tags", "tag", "studio"), true)
        val activity = HubValue(if (macro) "macro" else "template", name, owner)
        var taps = 0
        var holds = 0
        compose.setContent {
            MaterialTheme {
                HubValueHost(shared = false, load = {
                    record(HubValueRecord(owner, name), listOf(tag), localId = "42")
                    repeat(2) { i ->
                        record(HubValueRecord(HubEntityRef("timer", "quick_event_entry", i.toString()), "Meeting $i"),
                            listOf(tag, activity))
                    }
                }) {
                    QuickEventActionButton(
                        title = name, owner = owner.copy(canonicalId = "42"), hasRequiredFieldPrompt = !macro,
                        archived = false, macro = macro, readOnly = false, onTap = { taps++ },
                        onLongTap = { holds++ }, onEdit = {}, onArchive = {}, onDelete = {},
                    )
                }
            }
        }
        val title = compose.onNodeWithText(name, useUnmergedTree = true)
        title.assertHasNoClickAction()
        compose.onNode(hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHasClickAction()
        compose.onNodeWithContentDescription("Register event").assertDoesNotExist()
        compose.onNodeWithText("#studio").assertDoesNotExist()
        title.performTouchInput { click() }
        title.performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, holds) }
        compose.onNodeWithContentDescription(if (macro) "Group actions" else "Button actions").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Related events").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("#studio").assertHasClickAction()
        compose.onNodeWithText("Related events").performClick()
        compose.onNodeWithText("Timer · 2").assertIsDisplayed()
        compose.onNodeWithText("Meeting 0").assertIsDisplayed()
        compose.onNodeWithText("Meeting 1").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, holds) }
    }
}
