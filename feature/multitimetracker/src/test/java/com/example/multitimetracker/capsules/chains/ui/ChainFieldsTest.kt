package com.example.multitimetracker.capsules.chains.ui

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.example.multitimetracker.hub.addChains
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.TaskChain
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubValueRecord
import com.example.multitimetracker.model.TaskChainStep
import com.gernalix.personalhub.core.hubcontext.HubValueHost
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-w390dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChainFieldsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun domainOpensBothChainsAndExactResourcesStaySeparate() = checkLinks(running = false)

    @Test fun onlyRunningStepIsAssociatedWithItsRealSession() = checkLinks(running = true)

    private fun checkLinks(running: Boolean) {
        val chains = listOf("Studio start", "Camera walk", "Poster layout").mapIndexed { i, name ->
            val domain = if (i == 1) "photos.example.org" else "studio.example.org"
            val steps = listOf("plan", "brief", "journal").map { path ->
                TaskChainStep(path, "https://$domain/$path?project=$i", setOf(1L, 2L))
            }
            TaskChain(i + 1L, name, steps)
        }
        compose.setContent {
            MaterialTheme {
                HubValueHost(shared = false, load = {
                    val session = HubEntityRef("timer", "session", "live")
                    record(HubValueRecord(session, "Working on the plan"))
                    val run = if (running) ActiveChainRun(1, 0, 9) else null
                    addChains(chains, run, mapOf(9L to session), it::getString, mapOf(1L to "design", 2L to "office"))
                }) {
                    LazyColumn {
                        items(chains, key = { it.id }) { chain ->
                            ChainCard(chain, isRunning = running && chain.id == 1L, onStart = {}, onStop = {}, onEdit = {}, onDelete = {})
                        }
                    }
                }
            }
        }
        val fields = compose.onAllNodesWithText("Details", useUnmergedTree = true)
        compose.waitUntil(10_000) { fields.fetchSemanticsNodes().isNotEmpty() }
        fields.onFirst().performClick()
        compose.onNodeWithText("Hide details").assertExists()
        val plan = compose.onNodeWithText("studio.example.org/plan", useUnmergedTree = true)
        if (running) plan.assertHasClickAction() else plan.assertHasNoClickAction()
        compose.onNodeWithText("studio.example.org/brief", useUnmergedTree = true).assertHasNoClickAction()
        compose.onAllNodesWithText("project=", substring = true, useUnmergedTree = true).assertCountEquals(0)
        val domain = compose.onNodeWithText("studio.example.org", useUnmergedTree = true)
        domain.assertHasClickAction().performScrollTo().performClick()
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(dialog and hasText(if (running) "Timer · 3" else "Timer · 2")).assertIsDisplayed()
        val session = compose.onNode(dialog and hasText("Working on the plan"))
        if (running) session.assertIsDisplayed() else session.assertDoesNotExist()
        compose.onNode(dialog and hasText("Studio start")).assertIsDisplayed()
        compose.onNode(dialog and hasText("Poster layout")).assertIsDisplayed()
        compose.onNode(dialog and hasText("Camera walk")).assertDoesNotExist()
    }
}
