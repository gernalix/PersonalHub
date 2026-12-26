package com.gernalix.qa

import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.gernalix.common.settings.SettingsActivity
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Captures the same screens a user opens. Runs only with synthetic data on an ephemeral emulator. */
@RunWith(AndroidJUnit4::class)
class SettingsPreviewTest {
    @get:Rule val ui = createAndroidComposeRule<SettingsActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val owner = instrumentation.targetContext
    private val directory get() = File(owner.cacheDir, "review")

    private fun visible(text: String): SemanticsNodeInteraction {
        ui.waitUntil(15000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        return ui.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    }

    private fun open(text: String) = visible(text).assertIsEnabled().performClick()
    private fun back() {
        ui.onNodeWithContentDescription("Back").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("Data setup guide").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun dismiss() {
        ui.onNodeWithText("Cancel").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Cancel").fetchSemanticsNodes().isEmpty() }
    }

    private fun capture(step: String, expected: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        ui.onAllNodesWithText(expected)[0].assertIsDisplayed()
        assertTrue(device.waitForWindowUpdate(owner.packageName, 150) || device.currentPackageName == owner.packageName)
        SystemClock.sleep(120)
        require(device.currentPackageName == owner.packageName)
        val output = File(directory, step + ".png")
        assertTrue(device.takeScreenshot(output))
        assertTrue(output.length() > 4096L)
    }

    @Test fun captureSettingsFlow() {
        require(owner.packageName.endsWith(".qa") && (Build.HARDWARE in setOf("ranchu", "goldfish") || Build.MODEL.contains("sdk", true)))
        require(InstrumentationRegistry.getArguments().getString("synthetic") == "true")
        check(directory.isDirectory || directory.mkdirs())
        val title = owner.applicationInfo.loadLabel(owner.packageManager).toString()
        capture("01-settings", title)
        if (InstrumentationRegistry.getArguments().getString("second") == "true") return
        visible("Diagnostics")
        capture("02-more", "Privacy")
        open("Data setup guide")
        capture("03-guide", "Manage profiles")
        open("Manage profiles")
        capture("04-profiles", "New profile")
        open("New profile")
        capture("05-create", "Cancel")
        dismiss()
        back()
        open("Database & backup")
        capture("06-backup", "Add recipient")
        open("Add recipient")
        capture("07-recipient", "Cancel")
        dismiss()
        open("Protect new backups with your public age recipient.")
        capture("08-warning", "Turn off encryption?")
        dismiss()
        visible("Restore all profiles")
        capture("09-folder", "Restore all profiles")
        visible("Replace active database")
        capture("10-transfer", "Replace active database")
        open("Export active database")
        capture("11-export", "Cancel")
        dismiss()
        visible("Set up monitoring")
        capture("12-monitoring", "Set up monitoring")
        back()
        open("Local history")
        capture("13-history", "Search this profile")
        back()
        open("Home screen shortcuts")
        capture("14-shortcuts", "Home screen shortcuts")
        back()
        open("Privacy")
        capture("15-privacy", "Private storage")
        back()
        open("Diagnostics")
        capture("16-diagnostics", "Diagnostics")
    }
}
