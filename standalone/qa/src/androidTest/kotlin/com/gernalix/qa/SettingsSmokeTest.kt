package com.gernalix.qa

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.common.settings.SettingsActivity
import com.gernalix.common.settings.SettingsApplication
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsSmokeTest {
    @get:Rule val ui = createAndroidComposeRule<SettingsActivity>()

    private fun click(label: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(label).performScrollTo().assertIsEnabled().assertIsDisplayed().performClick()
    }

    private fun back() = ui.onNodeWithContentDescription("Back").performClick()

    @Test fun commonSettingsUseOnlyThisApplication() {
        val app = ui.activity.application as SettingsApplication
        assertTrue(app.options.isEmpty())
        click("Data setup guide")
        click("Manage profiles")
        click("New profile")
        ui.onNode(hasSetTextAction()).performTextInput("Synthetic")
        ui.onNodeWithText("Create").performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithText("Synthetic").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, app.backups.profiles.profiles().all.size)
        back()
        ui.onNodeWithText("Workflowy").assertDoesNotExist()
        click("Database & backup")
        ui.onNodeWithText("No folder selected").assertExists()
        ui.onNodeWithText("Add recipient").assertExists()
        click("Export active database")
        ui.waitUntil(10000) { ui.onAllNodesWithText("Cancel").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        ui.onNodeWithText("Cancel").assertDoesNotExist()
        back()
        click("Privacy")
        ui.onNodeWithText("Private storage").assertExists()
        back()
        click("Diagnostics")
        ui.onNodeWithText("Synthetic", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Shared source", substring = true).assertExists()
    }
}
