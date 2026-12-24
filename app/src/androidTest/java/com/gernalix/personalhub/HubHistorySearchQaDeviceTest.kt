package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.personalhub.capsules.shortcuts.HubModule
import com.gernalix.personalhub.capsules.shortcuts.LauncherShortcutsCapsule
import com.gernalix.personalhub.core.database.HubActivityStatus
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import com.gernalix.personalhub.ui.theme.PersonalHubTheme
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class HubHistorySearchQaDeviceTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun globalHistorySearchFiltersHiddenDiffAndUndoAreLive() {
        val context = qaContext()
        val seed = seedReversiblePlaceUpdate(context)
        val semanticUpdate = MutationEventStore.recent(seed.database.openHelper.readableDatabase)
            .single { it.eventType == "places.place.updated" && it.entityId == seed.placeId }
        assertTrue(semanticUpdate.beforeJson.orEmpty().contains(seed.hiddenBeforeNote))
        assertTrue(semanticUpdate.afterJson.orEmpty().contains("hidden-after-"))
        composeRule.setContent {
            PersonalHubTheme {
                Surface {
                    PersonalHubApp()
                }
            }
        }

        val searchLabel = context.getString(R.string.home_history_search)
        composeRule.onNodeWithTag("home-grid")
            .performScrollToNode(hasText(searchLabel))
        composeRule.onNodeWithText(searchLabel).performClick()
        composeRule.onNodeWithTag("history-module-filter").assertIsDisplayed()
        waitForText(seed.placeName)
        composeRule.onNodeWithText(historyDayLabel(System.currentTimeMillis())).assertIsDisplayed()

        composeRule.onNodeWithTag("history-query")
            .performTextReplacement(seed.hiddenBeforeNote)
        waitForText(seed.placeName)

        val places = context.getString(R.string.module_places)
        composeRule.onNodeWithTag("history-module-filter").performClick()
        composeRule.onNode(hasText(places) and hasClickAction()).performClick()
        waitForText(seed.placeName, present = false)
        // The same popup must remain open across multiple checkbox selections.
        composeRule.onNode(hasText(places) and hasClickAction()).assertIsDisplayed().performClick()
        waitForText(seed.placeName)
        composeRule.onNodeWithText(context.getString(android.R.string.ok)).performScrollTo().performClick()
        composeRule.onNodeWithTag("history-from")
            .performTextReplacement("2099-01-01 00:00")
        waitForText(seed.placeName, present = false)
        composeRule.onNodeWithTag("history-from").performTextClearance()
        waitForText(seed.placeName)

        val group = "history-row-semantic:${semanticUpdate.transactionId}:places"
        val undo = hasTestTag("history-undo") and hasAnyAncestor(hasTestTag(group)) and
            hasText(context.getString(R.string.activity_undo))
        composeRule.onNodeWithTag("history-results").performScrollToNode(hasTestTag(group))
        composeRule.waitUntil(timeoutMillis = 20_000L) {
            composeRule.onAllNodes(undo).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        val target = com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver.resolve(
            seed.database.openHelper.readableDatabase, semanticUpdate.transactionId)
        assertEquals(com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget.Activity(seed.updateActivityId), target)
        composeRule.onNode(undo).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitUntil(timeoutMillis = 7_000L) {
            runBlocking {
                seed.database.activityDao().byId(seed.updateActivityId)?.status ==
                    HubActivityStatus.REVERTED
            }
        }

        val db = seed.database.openHelper.readableDatabase
        val restored = db.query(
            "SELECT address, notes FROM places WHERE uuid=? LIMIT 1",
            arrayOf(seed.placeId),
        ).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getString(0) to cursor.getString(1)
        }
        assertEquals(seed.beforeAddress, restored.first)
        assertEquals(seed.hiddenBeforeNote, restored.second)
        val compensation = runBlocking {
            seed.database.activityDao().page("places", 1, null, null, 20)
                .firstOrNull { it.revertsActivityId == seed.updateActivityId }
        }
        assertNotNull("Undo must append a compensating history event", compensation)

        composeRule.onNodeWithText(context.getString(R.string.activity_back)).performClick()
        composeRule.onNodeWithTag("home-grid")
            .performScrollToNode(hasText(context.getString(R.string.settings_title)))
        composeRule.onNodeWithText(context.getString(R.string.settings_title)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.git_history_title))
            .assertDoesNotExist()
    }

    @Test
    fun compactHomeShowsEveryModuleAndKeepsTheSavedLayout() {
        val context = qaContext()
        val preferences = com.gernalix.personalhub.core.database.DatabasePreferences(context, "home_layout")
        val previous = preferences.getBoolean("compact", false)
        preferences.edit().putBoolean("compact", true).commit()
        try {
            composeRule.setContent { PersonalHubTheme { Surface { PersonalHubApp() } } }
            HubModule.entries.forEach {
                composeRule.onNodeWithTag("home-grid").performScrollToNode(hasText(context.getString(it.titleRes)))
                composeRule.onNodeWithText(context.getString(it.titleRes)).assertIsDisplayed()
            }
            listOf(R.string.home_context, R.string.home_tags, R.string.home_history_search,
                R.string.since_when_title, com.gernalix.personalhub.core.ui.R.string.countdown_title, R.string.settings_title).forEach {
                composeRule.onNodeWithTag("home-grid").performScrollToNode(hasText(context.getString(it)))
                composeRule.onNodeWithText(context.getString(it)).assertIsDisplayed()
            }
            listOf(R.string.home_alerts, R.string.home_notifications).forEach { labelRes ->
                val label = context.getString(labelRes)
                composeRule.onNodeWithTag("home-grid").performScrollToNode(hasText(label))
                composeRule.onNodeWithText(label).assertIsDisplayed()
            }
            composeRule.onNodeWithContentDescription(context.getString(com.gernalix.personalhub.core.ui.R.string.home_layout_extended)).assertIsDisplayed()
            composeRule.onNodeWithTag("home-layout-switch").performClick()
            composeRule.runOnIdle { assertTrue(!preferences.getBoolean("compact", true)) }
            composeRule.onNodeWithTag("home-layout-switch").performClick()
            composeRule.onNodeWithTag("home-layout-switch").assertIsDisplayed()
            composeRule.runOnIdle { assertTrue(preferences.getBoolean("compact", false)) }
        } finally { preferences.edit().putBoolean("compact", previous).commit() }
    }

    @Test
    fun auditButtonIsSeparateFromTheHumanHistoryTile() {
        val context = qaContext()
        composeRule.setContent {
            PersonalHubTheme {
                Surface {
                    PersonalHubApp()
                }
            }
        }

        composeRule.onNodeWithTag("home-audit-button").assertIsDisplayed().performClick()
        composeRule.onNodeWithText(context.getString(R.string.audit_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("history-module-filter").assertDoesNotExist()
    }

    @Test
    fun moduleScopeIsImmutableAndHasNoModuleFilter() {
        val context = qaContext()
        PersonalHubDatabase.get(context)
        val module = mutableStateOf("places")

        composeRule.setContent {
            PersonalHubTheme {
                Surface {
                    HubHistorySearchScreen(
                        onBack = {},
                        scopeModuleId = module.value,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("history-module-filter").assertDoesNotExist()
        composeRule.onNodeWithText(
            "${context.getString(R.string.activity_title)} · " +
                context.getString(R.string.module_places),
        ).assertIsDisplayed()

        composeRule.runOnIdle { module.value = "timer" }
        composeRule.onNodeWithTag("history-module-filter").assertDoesNotExist()
        composeRule.onNodeWithText(
            "${context.getString(R.string.activity_title)} · " +
                context.getString(R.string.module_timer),
        ).assertIsDisplayed()
    }

    @Test
    fun hubAndSettingsEntryPointsExposeTheirScopedHistoryTabs() {
        val context = qaContext()
        val preferences = com.gernalix.personalhub.core.database.DatabasePreferences(context, "home_layout")
        val previous = preferences.getBoolean("compact", false)
        preferences.edit().putBoolean("compact", false).commit()
        val generation = mutableStateOf(0)
        try {
            composeRule.setContent { PersonalHubTheme { Surface { PersonalHubApp(generation.value) } } }
            listOf(R.string.home_context to R.string.app_name, R.string.settings_title to R.string.settings_title,
                R.string.since_when_title to R.string.since_when_title,
                com.gernalix.personalhub.core.ui.R.string.countdown_title to com.gernalix.personalhub.core.ui.R.string.countdown_title).forEach { (entry, scopeTitle) ->
                composeRule.onNodeWithTag("home-grid").performScrollToNode(hasText(context.getString(entry)))
                composeRule.onNodeWithText(context.getString(entry)).performClick()
                composeRule.onNodeWithTag("module-history-tab").assertIsDisplayed().performClick()
                composeRule.onNodeWithText("${context.getString(R.string.activity_title)} · ${context.getString(scopeTitle)}").assertIsDisplayed()
                composeRule.onNodeWithTag("history-module-filter").assertDoesNotExist()
                composeRule.runOnIdle { generation.value += 1 }
            }
        } finally { preferences.edit().putBoolean("compact", previous).commit() }
    }

    @Test
    fun zz_allOwnerActivitiesExposeTheirSharedHistoryTabWithTheCorrectScope() {
        val context = qaContext()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val entries = HubModule.entries.filter(HubModule::hasSharedHistory).map { module ->
            LauncherShortcutsCapsule.moduleIntent(context, module) to context.getString(module.titleRes)
        } + listOf(
            com.gernalix.personalhub.notifications.api.NotificationsRoute.intent(context) to
                context.getString(R.string.home_notifications),
            Intent(context, HubTagsActivity::class.java) to "Tags",
        )
        entries.forEachIndexed { index, (intent, name) ->
            try {
                verifyOwner(context, device, intent, name)
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Missing QA owner $index tab", error)
            } catch (error: AssertionError) {
                throw AssertionError("QA owner $index navigation", error)
            }
        }
    }

    private fun verifyOwner(context: Context, device: UiDevice, intent: Intent, name: String) {
        androidx.test.core.app.ActivityScenario.launch<android.app.Activity>(intent).use { scenario ->
            val deny = By.res(java.util.regex.Pattern.compile(".*:id/permission_deny(?:_and_dont_ask_again)?_button"))
                .pkg(java.util.regex.Pattern.compile("com\\.(google\\.android|android)\\.permissioncontroller"))
            val later = By.pkg(context.packageName).text(context.getString(
                com.example.multitimetracker.R.string.notification_permission_not_now))
            val tab = "module-history-tab"
            val people = name == context.getString(HubModule.PEOPLE.titleRes)
            var denied = false
            if (people) {
                device.wait(Until.findObject(deny), 3_000)?.let {
                    it.click()
                    denied = true
                    device.waitForIdle(500)
                }
            }
            composeRule.waitUntil(25_000) {
                device.findObject(deny)?.let {
                    it.click()
                    denied = true
                }
                device.findObject(later)?.click()
                device.currentPackageName == context.packageName &&
                    composeRule.onAllNodesWithTag(tab, useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            assertEquals("The QA app must own the foreground before input", context.packageName, device.currentPackageName)
            assertNull("Legacy Timer Timeline must not be reachable",
                device.findObject(By.pkg(context.packageName).text("Timeline")))
            composeRule.onNodeWithTag(tab, useUnmergedTree = true).assertIsDisplayed().performClick()
            val expected = "${context.getString(R.string.activity_title)} · $name"
            composeRule.waitUntil(20_000) {
                composeRule.onAllNodesWithText(expected).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            composeRule.onNodeWithText(expected).assertIsDisplayed()
            composeRule.onNodeWithTag("history-module-filter").assertDoesNotExist()
            device.waitForIdle(1_000)
            // A module may bring its keyboard up on entry. Back would then
            // dismiss the IME instead of exercising the History back handler.
            fun ownerReady(): Boolean {
                var ready = false
                if (scenario.state != androidx.lifecycle.Lifecycle.State.RESUMED) return false
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                    val visible = androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(ime) == true
                    if (visible) androidx.core.view.WindowCompat.getInsetsController(activity.window, view).hide(ime)
                    ready = view.hasWindowFocus() && !visible
                }
                return ready
            }
            composeRule.waitUntil(15_000) {
                device.currentPackageName == context.packageName && ownerReady()
            }
            composeRule.onNodeWithText(expected).assertIsDisplayed()
            // Send exactly one Back key and check both the owner and destination.
            InstrumentationRegistry.getInstrumentation()
                .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            if (people && denied) {
                check(!device.wait(Until.hasObject(deny), 3_000)) {
                    "People repeated a denied permission request after History"
                }
            }
            // The tab itself is also present in History. Wait for navigation to
            // complete, then verify both the returned owner and the closed scope.
            fun hasTab() = composeRule.onAllNodesWithTag("module-content-tab")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            fun hasHistory() = composeRule.onAllNodesWithText(expected)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            try {
                composeRule.waitUntil(20_000) {
                    if (people && denied) {
                        check(!device.hasObject(deny)) {
                            "People repeated a denied permission request after History"
                        }
                    }
                    device.currentPackageName == context.packageName && hasTab() && !hasHistory()
                }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                val foreground = device.currentPackageName.orEmpty()
                val reason = when {
                    foreground == context.packageName -> "owner"
                    foreground.endsWith(".permissioncontroller") -> "permission"
                    foreground.contains("launcher") -> "home"
                    foreground.contains("inputmethod") -> "ime"
                    else -> "other"
                }
                throw AssertionError(
                    "Back result: ${scenario.state.name} window=$reason content=${hasTab()} " +
                        "history=${hasHistory()} denied=$denied prompt=${device.hasObject(deny)}", timeout)
            }
            composeRule.onNodeWithTag("module-content-tab").assertIsDisplayed()
            composeRule.onNodeWithText(expected).assertDoesNotExist()
        }
    }

    @Test
    fun zz_placesAndTimerEntryPointsOpenTheSharedScopedScreen() {
        val context = qaContext()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        for (module in listOf(HubModule.PLACES, HubModule.TIMER)) {
            verifyOwner(context, device, LauncherShortcutsCapsule.moduleIntent(context, module),
                context.getString(module.titleRes))
        }
    }

    private fun qaContext(): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*"))) {
            "History/Search QA must run against the isolated .qa package"
        }
        check(
            android.os.Build.MODEL.contains("Pixel", ignoreCase = true) ||
                android.os.Build.MODEL.contains("sdk", ignoreCase = true),
        ) {
            "History/Search QA requires an isolated Pixel QA package"
        }
        check(com.gernalix.personalhub.core.database.DatabaseStartupGate.status(context).ready)
        return context
    }

    private fun seedReversiblePlaceUpdate(context: Context): PlaceSeed {
        val database = PersonalHubDatabase.get(context)
        val db = database.openHelper.writableDatabase
        val suffix = System.currentTimeMillis().toString()
        val placeId = UUID.randomUUID().toString()
        val placeName = "QA History Place $suffix"
        val beforeAddress = "Before address $suffix"
        val afterAddress = "After address $suffix"
        val hiddenBeforeNote = "hidden-before-$suffix"
        val hiddenAfterNote = "hidden-after-$suffix"
        val now = System.currentTimeMillis()

        db.execSQL(
            """
            INSERT INTO places(
                uuid,nickname,address,lat,lon,radius_m,notes,source_app,
                created_at,updated_at,archived,first_check_in_at_place
            ) VALUES(?,?,?,NULL,NULL,NULL,?,'qa',?,?,0,NULL)
            """.trimIndent(),
            arrayOf<Any>(
                placeId,
                placeName,
                beforeAddress,
                hiddenBeforeNote,
                now,
                now,
            ),
        )
        db.execSQL(
            "DELETE FROM hub_activity_log WHERE module_id='places' AND entity_id=?",
            arrayOf(placeId),
        )
        db.execSQL(
            "UPDATE places SET address=?, notes=?, updated_at=? WHERE uuid=?",
            arrayOf<Any>(afterAddress, hiddenAfterNote, now + 1, placeId),
        )

        val update = runBlocking {
            database.activityDao().page("places", 1, null, null, 20)
                .single {
                    it.action == "place_updated" &&
                        it.entityId == placeId
                }
        }
        assertTrue(update.reversible)
        return PlaceSeed(
            database = database,
            placeId = placeId,
            placeName = placeName,
            beforeAddress = beforeAddress,
            hiddenBeforeNote = hiddenBeforeNote,
            updateActivityId = update.id,
        )
    }

    private fun waitForText(text: String, present: Boolean = true) {
        composeRule.waitUntil(timeoutMillis = 7_000L) {
            val found = composeRule
                .onAllNodesWithText(text, substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
            found == present
        }
    }

    private data class PlaceSeed(
        val database: PersonalHubDatabase,
        val placeId: String,
        val placeName: String,
        val beforeAddress: String,
        val hiddenBeforeNote: String,
        val updateActivityId: String,
    )
}
