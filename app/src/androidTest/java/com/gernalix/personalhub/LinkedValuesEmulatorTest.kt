package com.gernalix.personalhub

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

abstract class LinkedPreviewDevice {
    @get:Rule val compose = createEmptyComposeRule()
    protected val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val device get() = UiDevice.getInstance(instrumentation)
    protected fun screen(name: String, uri: Uri? = null, block: () -> Unit) {
        val intent = Intent().setClassName(context.packageName, name)
        if (uri != null) intent.setAction(Intent.ACTION_VIEW).setData(uri)
        ActivityScenario.launch<Activity>(intent).use { scenario ->
            scenario.onActivity { check(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0) }
            block()
        }
    }

    protected fun record(ref: HubEntityRef, block: () -> Unit) {
        val target = runBlocking { requireNotNull(HubContextRuntime.adapter(ref.moduleId, ref.entityKind).openTarget(ref.canonicalId)) }
        screen(requireNotNull(target.activityClassName), Uri.parse(target.uri), block)
    }

    protected fun node(match: SemanticsMatcher): SemanticsNodeInteraction {
        val nodes = compose.onAllNodes(match, useUnmergedTree = true)
        try {
            compose.waitUntil(20_000) {
                nodes.fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        } catch (e: Throwable) {
            // Emulator-only synthetic labels, no serialized database rows or form contents.
            runCatching { capture("timeout") }
            val seen = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text?.take(35) }.take(35)
            fun present(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            throw AssertionError("Missing ${match.description}. Dialog=${present(isDialog())} " +
                "popup=${present(isPopup())} Visible fixture labels $seen", e)
        }
        return nodes.onFirst()
    }

    protected fun text(value: String) = node(hasText(value, substring = true))
    protected fun resultGroup(label: String) {
        val dialog = hasAnyAncestor(isDialog())
        val header = hasText(label, substring = true)
        val rows = node(dialog and hasScrollToIndexAction())
        if (compose.onAllNodes(dialog and header, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            rows.performScrollToNode(header)
        }
        node(dialog and header).assertIsDisplayed()
    }

    protected fun link(value: String): SemanticsNodeInteraction {
        val node = node(hasText(value, substring = true) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult))
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        check(layouts.isNotEmpty() && layouts.all { it.lineCount == 1 }) { "A linked value split across lines" }
        return node
    }
    protected fun back() {
        device.pressBack()
        compose.waitForIdle()
    }

    // On subsequent launches Android offers "Don't ask again" instead of the original denial.
    protected fun skipContactsPermission(firstWaitMs: Long = 2300, nextWaitMs: Long = 900) {
        compose.waitForIdle()
        val deny = By.res(java.util.regex.Pattern.compile(".*:id/permission_deny(?:_and_dont_ask_again)?_button"))
            .pkg(java.util.regex.Pattern.compile("com\\.(google\\.android|android)\\.permissioncontroller"))
        repeat(4) {
            val prompt = device.wait(Until.findObject(deny), if (it == 0) firstWaitMs else nextWaitMs) ?: return
            prompt.click()
            device.waitForIdle(500)
        }
    }

    protected fun dismissUpdate() {
        val prompt = By.pkg(context.packageName).textStartsWith("App updated to v")
        if (device.hasObject(prompt)) {
            requireNotNull(device.findObject(By.pkg(context.packageName).text("OK"))).click()
            check(device.wait(Until.gone(prompt), 4000))
        }
    }

    protected fun capture(label: String, dialog: Boolean = false) {
        compose.waitForIdle()
        dismissUpdate()
        device.waitForIdle(500)
        check(device.currentPackageName == context.packageName)
        instrumentation.runOnMainSync {
            val windows = WindowInspector.getGlobalWindowViews().filter { it.isShown }.mapNotNull { it.layoutParams as? WindowManager.LayoutParams }
            check(windows.size >= if (dialog) 2 else 1) { "Missing window for $label" }
            check(windows.none { it.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 })
        }
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val colors = mutableSetOf<Int>()
            for (x in bitmap.width / 10 until bitmap.width * 9 / 10 step 7) {
                for (y in bitmap.height / 8 until bitmap.height * 7 / 8 step 7) colors.add(bitmap.getPixel(x, y))
            }
            check(colors.size > 12) { "Empty capture $label" }
            File(context.filesDir, "linked-values-qa").apply { mkdirs() }.resolve("$label.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
        compose.onAllNodesWithText("Some linked records could not be loaded.", useUnmergedTree = true).assertCountEquals(0)
    }

    protected fun linkOrSkipReminder() {
        dismissUpdate()
        val later = context.getString(com.example.multitimetracker.R.string.notification_permission_not_now)
        val rationale = compose.onAllNodesWithText(later, useUnmergedTree = true)
        if (rationale.fetchSemanticsNodes().isNotEmpty()) rationale.onFirst().performClick()
        compose.waitUntil(4000) { rationale.fetchSemanticsNodes().isEmpty() }
        val exact = context.getString(com.example.multitimetracker.R.string.exact_alarm_permission_title)
        if (compose.onAllNodesWithText(exact, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
            val cancel = context.getString(com.example.multitimetracker.R.string.annulla)
            node(hasText(cancel) and hasAnyAncestor(isDialog())).performClick()
            compose.waitForIdle()
        }
    }

}

@RunWith(AndroidJUnit4::class)
class LinkedValuesEmulatorTest : LinkedPreviewDevice() {
    private lateinit var fixture: LinkedValuesFixtures

    @Before fun prepare() {
        fixture = LinkedValuesFixtures(context)
        runBlocking { fixture.seed() }
    }

    @Test fun people() = record(HubEntityRef("people", "person", fixture.person)) {
        // A fresh device asks for phone access. The synthetic profile should work with no permissions.
        skipContactsPermission(firstWaitMs = 9500, nextWaitMs = 1800)
        for ((part, caption) in listOf("Aster" to "First name", "Reed" to "Last name")) {
            link(part).performClick()
            val sheet = hasAnyAncestor(isDialog())
            node(sheet and hasText(caption)).assertIsDisplayed()
            node(sheet and hasText("People · 2")).assertIsDisplayed()
            compose.onAllNodes(sheet and hasText("Aster Reed"), useUnmergedTree = true).assertCountEquals(2)
            compose.onAllNodes(sheet and hasText("Finance ·", substring = true), useUnmergedTree = true).assertCountEquals(0)
            back()
        }
        val company = link("Orchid Laboratory")
        capture("people")
        company.performClick()
        text("People · 2")
        text("Erin Park")
        capture("people-company", true)
        back()
        val secondCompany = """UPDATE contact_fields SET value=? WHERE field_type='company'
            AND contact_id != (SELECT id FROM contacts WHERE public_id=?)"""
        val companyName = fixture.sql.query("SELECT value FROM contact_fields WHERE field_type='company' LIMIT 1").use {
            check(it.moveToFirst())
            it.getString(0)
        }
        try {
            fixture.sql.execSQL(secondCompany, arrayOf<Any?>("Different company", fixture.person))
            val companyTap = compose.onAllNodes(hasText("Orchid Laboratory", substring = true) and hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button), useUnmergedTree = true)
            compose.waitUntil(8000) { companyTap.fetchSemanticsNodes().isEmpty() }
            text("Orchid Laboratory")
        } finally {
            fixture.sql.execSQL(secondCompany, arrayOf<Any?>(companyName, fixture.person))
        }
        link("Orchid Laboratory")
        node(hasTestTag("contact-related-records") and hasClickAction()).performClick()
        text("Finance · 2")
        text("Sex · 2")
        capture("people-associated", true)
        text("Harbour Market").performClick()
        text("Harbour Market")
        capture("from-person-finance")
    }

    @Test fun places() = record(HubEntityRef("places", "place", fixture.place)) {
        link("Harbour Road")
        capture("places")
        link("Harbour Road").performClick()
        text("Places · 2")
        text("Glass Hall")
        capture("places-address", true)
        back()
        link("North Dock").performScrollTo().performClick()
        resultGroup("Shipments · 2")
        capture("places-associated", true)
    }

    @Test fun finance() = screen("com.gernalix.personalhub.soldi.SoldiActivity") {
        val title = link("Harbour Market")
        link("Daily")
        link("Groceries")
        text("#weekend")
        val card = link("1234")
        check(fixture.sql.query("SELECT COUNT(*) FROM finance_cards WHERE bank='Revolut'").use {
            it.moveToFirst() && it.getInt(0) == 2
        })
        capture("finance")
        card.performClick()
        text("2 transactions · 4 products")
        compose.onAllNodesWithText("9876", substring = true, useUnmergedTree = true).assertCountEquals(0)
        capture("finance-card", true)
        back()
        title.performClick()
        text("2 transactions · 4 products")
        capture("finance-results", true)
        back()
        node(hasContentDescription("Show products")).performClick()
        link("Oat bar")
        link("Orange juice")
        val vertical = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        val entry = compose.onAllNodes(vertical and hasAnyDescendant(hasText("Orange juice")), useUnmergedTree = true)
        if (entry.fetchSemanticsNodes().isNotEmpty()) entry.onFirst().performTouchInput { swipeUp() }
        capture("finance-fields")
        link("Oat bar").performScrollTo().performClick()
        node(hasAnyAncestor(isDialog()) and hasText("2 transactions · 2 products", substring = true))
        resultGroup("Shipments · 2")
        capture("finance-product", true)
    }

    @Test fun shipments() = screen("com.gernalix.personalhub.shipments.ShipmentsActivity") {
        link("GLS")
        capture("shipments")
        link("GLS").performClick()
        text("Shipments · 2")
        capture("carrier", true)
        back()
        text("Details").performClick()
        link("Tea set")
        capture("shipments-fields")
        link("Tea set").performClick()
        text("Shipments · 2")
        capture("shared-order", true)
    }

    @TableProbe("sex_encounters")
    @Test fun encounters() = screen("com.gernalix.personalhub.sesso.SessoActivity") {
        link("Aster Reed")
        capture("encounters")
        link("Oral sex").performClick()
        text("Sex · 3")
        capture("encounter-practice", true)
        back()
        text("Details").performClick()
        link("No pain")
        capture("encounter-fields")
        link("No pain").performClick()
        text("Sex · 2")
        capture("false-not-missing", true)
        back()
        text("Edit").performClick()
        text("Edit encounter")
        capture("encounter-detail")
        text("Back").performClick()
        text("Leave the form?")
        capture("encounter-question", true)
    }

    @Test fun timer() = screen("com.example.multitimetracker.MainActivity") {
        compose.waitForIdle()
        link("Riverside walk")
        linkOrSkipReminder()
        capture("timer")
        link("Riverside walk").performClick()
        text("Timer · 2")
        capture("timer-activity", true)
        back()
        text("Details").performClick()
        link("Aster Reed")
        capture("timer-fields")
        link("Aster Reed").performScrollTo().performClick()
        resultGroup("Sex · 2")
        capture("timer-associated", true)
    }

    @Test fun events() = screen("com.example.multitimetracker.MainActivity") {
        compose.waitForIdle()
        linkOrSkipReminder()
        // Wait for the initial Timer snapshot before switching tabs. Both tabs
        // have a scrollable grid, and the Events grid starts with an empty snapshot.
        link("Riverside walk")
        linkOrSkipReminder()
        node(hasText("Events")).performClick()
        node(hasScrollToIndexAction() and hasAnyDescendant(hasText("School pickup", substring = true)))
        linkOrSkipReminder()
        node(hasScrollToIndexAction()).performScrollToNode(hasText("Bicycle", substring = true))
        link("School pickup")
        link("Bicycle").performClick()
        text("Timer · 2")
        capture("event-field", true)
        back()
        link("School pickup").performClick()
        text("Timer · 2")
        capture("event-template", true)
        back()
        val details = hasText("Details") and hasAnyAncestor(hasAnyDescendant(hasText("Bicycle", substring = true)))
        node(details).performScrollTo().performClick()
        node(hasScrollToIndexAction()).performScrollToNode(hasText("Morning cycle", substring = true) and hasClickAction())
        link("Morning cycle").performScrollTo().performClick()
        text("Timer · 2")
        capture("event-macro", true)
    }

    @Test fun counters() = screen("com.gernalix.personalhub.SinceWhenActivity") {
        link("Aster Reed")
        capture("counters-main")
        link("Aster Reed").performClick()
        text("Since When · 2")
        capture("counters", true)
    }

    @Test fun substances() = screen("com.gernalix.sostanze.MainActivity") {
        link("Vitamin QA")
        capture("substances-main")
        link("Vitamin QA").performClick()
        text("Substances · 3")
        text("Notifications · 2")
        capture("substances", true)
        check(fixture.sql.query("SELECT COUNT(*) FROM intake_events").use { it.moveToFirst(); it.getInt(0) == 2 })
    }

    @Test fun notifications() = screen("com.gernalix.personalhub.notifications.capsules.archive.NotificationsActivity") {
        text("Morning message")
        capture("notifications")
        // The title can itself be a text link. Touch the body to check the original event.
        text("Morning message").performScrollTo().performClick()
        link("Club messages")
        capture("notification-detail", true)
        link("Club messages").performClick()
        text("Morning message 1")
        capture("notification-channel", true)
        back()
        back()
        text("Conversations").performClick()
        link("Book club")
        capture("conversations")
        link("Book club").performClick()
        text("Morning message 1")
        capture("notification-conversation", true)
    }

    @Test fun reminders() = screen("com.gernalix.personalhub.notifications.capsules.archive.NotificationsActivity") {
        text("PH reminders").performClick()
        link("Vitamin QA")
        capture("reminders-main", true)
        link("Vitamin QA").performClick()
        text("Notifications · 2")
        capture("reminder-target", true)
    }

    @Test fun history() = screen("com.gernalix.personalhub.HubDeepLinkActivity", HubDeepLinkContract.moduleHistoryUri("people")) {
        node(hasTestTag("history-details")).performClick()
        capture("history-detail")
        link("People").performClick()
        // The parent timeline already has a count. Only the new dialog can
        // prove that following this link opened and loaded the selected module.
        val dialog = hasAnyAncestor(isDialog())
        val loaded = compose.onAllNodes(dialog and hasTestTag("history-loaded-count"), useUnmergedTree = true)
        compose.waitUntil(20_000) {
            loaded.fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1 && loaded.onFirst().isDisplayed()
        }
        node(dialog and hasText("People", substring = true)).assertIsDisplayed()
        loaded.onFirst().assertIsDisplayed()
        capture("history-module", true)
    }

    @Test fun database() = screen("com.gernalix.personalhub.DatabaseActivity") {
        text("Database and backup")
        capture("database")
    }
}
