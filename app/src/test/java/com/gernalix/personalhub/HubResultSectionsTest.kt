package com.gernalix.personalhub

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.ui.HubTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-w390dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HubResultSectionsTest {
    @get:Rule val compose = createComposeRule()

    private fun header(name: String, expanded: Boolean = true): SemanticsNodeInteraction =
        compose.onNodeWithText(name).assertIsDisplayed().assertHasClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, if (expanded) "Expanded" else "Collapsed"))

    @Test fun collapseIsPerModuleSurvivesRefreshAndKeepsTheOriginalDestination() {
        val parcel = HubEntityRef("shipments", "parcel", "same")
        val session = HubEntityRef("timer", "session", "same")
        val destination = HubEntityRef("timer", "session", "destination")
        val packages = mutableStateOf(listOf(HubValueRecord(parcel, "Travel case")))
        var opened: HubEntityRef? = null
        var dismissed = 0
        val selection = mutableStateOf("date")
        compose.setContent {
            val sections = remember(selection.value) { HubResultSections() }
            val profile = DatabaseProfiles.activeProfileId(LocalContext.current)
            HubTheme(false) {
                LazyColumn(state = sections.listState) {
                    hubValueGroup(sections, "shipments", packages.value, profile, dismiss = { dismissed++ })
                    hubValueGroup(sections, "timer", listOf(HubValueRecord(session, "Design review", destination = destination)),
                        profile, onOpen = { opened = it; true }, dismiss = { dismissed++ })
                }
            }
        }
        compose.onNodeWithText("Travel case").assertIsDisplayed()
        header("Shipments · 1").performClick()
        compose.onNodeWithText("Travel case").assertDoesNotExist()
        header("Timer · 1")
        compose.onNodeWithText("Design review").assertIsDisplayed()
        compose.runOnIdle { packages.value += HubValueRecord(parcel.copy(canonicalId = "second"), "Cups") }
        header("Shipments · 2", expanded = false)
        compose.onNodeWithText("Cups").assertDoesNotExist()
        header("Timer · 1").performClick()
        header("Shipments · 2", expanded = false).performClick()
        compose.onNodeWithText("Cups").assertIsDisplayed()
        compose.onNodeWithText("Design review").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(opened)
            assertEquals(0, dismissed)
            selection.value = "person"
        }
        header("Timer · 1")
        compose.onNodeWithText("Design review").performClick()
        compose.runOnIdle {
            assertEquals(destination, opened)
            assertEquals(1, dismissed)
        }
    }

    @Test fun pinnedHeaderCanCollapseALongHistoryWithoutSkippingTheNextModule() {
        val rows = (1..200).toList()
        compose.setContent {
            val sections = remember { HubResultSections() }
            HubTheme(true) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    Surface(Modifier.width(320.dp).height(470.dp)) {
                        LazyColumn(state = sections.listState) {
                            hubResultRows(sections, "timer", rows, key = { it.toString() }) {
                                Text("Session $it", Modifier.height(58.dp))
                            }
                            hubResultRows(sections, "soldi", rows, key = { it.toString() }) {
                                Text("Market $it", Modifier.height(58.dp))
                            }
                            hubResultRows(sections, "people", emptyList<String>(), key = { it }) { Text(it) }
                        }
                    }
                }
            }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(120)
        header("Timer · 200")
        compose.onNodeWithText("Session 1").assertDoesNotExist()
        compose.onNodeWithText("Session 123").assertIsDisplayed()
        header("Timer · 200").performClick()
        header("Timer · 200", expanded = false)
        header("Finance · 200")
        compose.onNodeWithText("Market 1").assertIsDisplayed()
        compose.onNodeWithText("People · 0").assertDoesNotExist()
        header("Timer · 200", expanded = false).performClick()
        compose.onNodeWithText("Session 1").assertIsDisplayed()
        compose.onNodeWithText("Session 123").assertDoesNotExist()
        list.performScrollToIndex(201)
        header("Finance · 200")
        compose.onNodeWithText("Market 1").assertIsDisplayed()
    }

    @Test fun actualDialogAllowsTagDrillDownWithoutOpeningTheParentRow() {
        val topic = HubValue("topic", "Design")
        val tag = HubValue("tag", "studio", HubEntityRef("tags", "tag", "studio"), personalTag = true)
        val rows = listOf(
            HubValueRecord(HubEntityRef("shipments", "shipment", "box"), "Parcel"),
            HubValueRecord(HubEntityRef("timer", "session", "plan"), "Planning"),
            HubValueRecord(HubEntityRef("soldi", "transaction", "ink"), "Ink"),
        )
        var opened = false
        compose.setContent {
            HubTheme(false) {
                HubValueHost(shared = false, onOpen = { opened = true; true }, load = {
                    record(rows[0], listOf(topic, tag))
                    record(rows[1], listOf(topic))
                    record(rows[2], listOf(tag))
                }) { HubValueText(topic.label, topic) }
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Design") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Design").performClick()
        header("Shipments · 1")
        header("Timer · 1")
        compose.onNodeWithText("Shipments · 1", useUnmergedTree = true).assertHasClickAction().performClick()
        compose.onNodeWithText("Parcel").assertDoesNotExist()
        header("Shipments · 1", expanded = false).performClick()
        compose.onNodeWithText("#studio").assertHasClickAction().performClick()
        header("Shipments · 1")
        header("Finance · 1")
        compose.onNodeWithText("Planning").assertDoesNotExist()
        compose.onNodeWithText("Ink").assertIsDisplayed()
        compose.runOnIdle { assertFalse(opened) }
    }

    @Test fun collapsingHistoryPreservesLoadedPageAndIndependentFinanceGroups() {
        val more = mutableStateOf(true)
        compose.setContent {
            val sections = remember { HubResultSections() }
            HubTheme(false) {
                LazyColumn(state = sections.listState) {
                    hubResultRows(sections, "soldi.transactions", listOf("Market"),
                        com.gernalix.personalhub.soldi.R.string.soldi_facet_transactions,
                        key = { it }) { Text("Payment") }
                    hubResultRows(sections, "soldi.products", listOf("Market"),
                        com.gernalix.personalhub.soldi.R.string.soldi_facet_products, key = { it }) { Text("Oat milk") }
                    if (hubResultHeader(sections, "history", 50, R.string.activity_title, hasNext = more.value)) {
                        historyResultItem("day", grouped = true) { Text("Today") }
                        historyResultItem("event", grouped = true, last = true) { Text("Edit") }
                    }
                }
            }
        }
        header("History · 50+").performClick()
        compose.onNodeWithText("Edit").assertDoesNotExist()
        compose.onNodeWithText("Today").assertDoesNotExist()
        compose.onNodeWithText("Payment").assertIsDisplayed()
        header("Purchased products · 1").performClick()
        compose.onNodeWithText("Oat milk").assertDoesNotExist()
        compose.runOnIdle { more.value = false }
        header("History · 50", expanded = false).performClick()
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Edit").assertIsDisplayed()
        compose.onNodeWithText("Payment").assertIsDisplayed()
        compose.onNodeWithText("Oat milk").assertDoesNotExist()
    }
}
