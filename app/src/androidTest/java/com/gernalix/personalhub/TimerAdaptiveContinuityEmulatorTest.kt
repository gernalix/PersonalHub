package com.gernalix.personalhub

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** QA-only: recreate the real Timer Activity without saving any data. */
@RunWith(AndroidJUnit4::class)
class TimerAdaptiveContinuityEmulatorTest {
    @get:Rule val compose = createAndroidComposeRule<com.example.multitimetracker.MainActivity>()

    @Test fun openSessionDraftSurvivesActivityRecreation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.MODEL.contains("sdk", true) || Build.HARDWARE in setOf("goldfish", "ranchu"))
        val draft = "Adaptive draft"
        waitForTag("new-session-action")
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        try {
            device.setOrientationNatural()
            compose.onNodeWithTag("new-session-action").performClick()
            compose.onNode(hasSetTextAction() and hasText(
                context.getString(com.example.multitimetracker.R.string.titolo_opzionale)
            )).performTextReplacement(draft)

            device.setOrientationLeft()
            compose.waitForIdle()
            compose.onNode(hasSetTextAction() and hasText(draft)).assertIsDisplayed()

            compose.activityRule.scenario.recreate()
            waitForTag("timer-session-editor")
            compose.onNode(hasSetTextAction() and hasText(draft)).assertIsDisplayed()
            compose.onNodeWithContentDescription(
                context.getString(com.example.multitimetracker.R.string.annulla)
            ).performClick()
            compose.onNodeWithTag("timer-session-editor").assertDoesNotExist()
        } finally {
            device.setOrientationNatural()
            device.unfreezeRotation()
        }
    }

    private fun waitForTag(tag: String) = compose.waitUntil(25_000) {
        try {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        } catch (error: IllegalStateException) {
            // Cold startup can show the database preparation view before Compose is installed.
            if (error.message?.startsWith("No compose hierarchies") == true) false else throw error
        }
    }
}
