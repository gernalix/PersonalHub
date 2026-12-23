package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.example.multitimetracker.MainActivity
import com.example.multitimetracker.R
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.util.CapsuleWriteApi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(CapsuleWriteApi::class)
class RandomTimerPromptPixelTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun recentRandomPromptsOnceAndOrdinaryTimerDoesNotResurfaceAnOlderResult() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.MANUFACTURER.equals("Google", true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
        val core = DefaultSessionCore(context)
        check(core.readAllSessions().isEmpty())
        val start = System.currentTimeMillis() - 300_000
        fun finishRandom(at: Long): Long {
            val id = core.insertSession("QA Random", at, null, emptySet(), at + 60_000)
            RandomTimerStore.saveRun(context, id, 1)
            core.updateSessionTimes(id, at, at + 60_000)
            check(core.readSessionById(id)?.endMs == at + 60_000)
            return id
        }
        val previous = finishRandom(start)
        core.insertSession("QA Ordinary", start + 61_000, start + 81_000, emptySet())
        val prompt = context.getString(R.string.random_timer_prompt_title)
        val startAction = context.getString(R.string.random_timer_start)
        fun launch() = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        fun waitForTimer() {
            compose.waitUntil(20_000) { compose.onAllNodesWithText(startAction).fetchSemanticsNodes().isNotEmpty() }
        }

        launch().use {
            waitForTimer()
            compose.onNodeWithText(prompt).assertDoesNotExist()
        }
        val latest = finishRandom(start + 120_000)
        launch().use { scenario ->
            compose.waitUntil(20_000) { compose.onAllNodesWithText(prompt).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(prompt).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.annulla)).performClick()
            waitForTimer()
            compose.onNodeWithText(prompt).assertDoesNotExist()
            scenario.recreate()
            waitForTimer()
            compose.onNodeWithText(prompt).assertDoesNotExist()
        }
        launch().use {
            waitForTimer()
            compose.onNodeWithText(prompt).assertDoesNotExist()
        }
        assertEquals(latest, RandomTimerStore.unansweredCompletedSession(context,
            core.readAllSessions().filter { it.id != previous })?.id)
    }
}
