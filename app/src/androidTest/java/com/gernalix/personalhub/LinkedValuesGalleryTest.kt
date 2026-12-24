package com.gernalix.personalhub

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LinkedValuesGalleryTest : LinkedPreviewDevice() {
    private lateinit var gallery: LinkedGalleryFixtures

    @Before fun setup() {
        gallery = LinkedGalleryFixtures(context)
        if (InstrumentationRegistry.getArguments().getString("existingGallery") == "true") {
            check(gallery.person.isNotBlank() && gallery.place.isNotBlank())
        } else {
            runBlocking { gallery.prepare() }
        }
    }

    private fun waitForTags() {
        val tags = compose.onAllNodes(hasText("#", substring = true), useUnmergedTree = true)
        compose.waitUntil(12_000) {
            tags.fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }.filter { it.startsWith("#") && it.length > 1 }.distinct().size >= 2
        }
    }

    private fun snap(label: String, requireTags: Boolean = true, dialog: Boolean = false) {
        compose.waitForIdle()
        dismissUpdate()
        if (requireTags) try { waitForTags() } catch (failure: Throwable) {
            capture("check-$label")
            throw failure
        }
        capture("full-$label", dialog)
    }

    private fun more(value: String = "Details") {
        node(hasText(value)).performClick()
        compose.waitForIdle()
    }

    private fun scrollTo(value: String) {
        val match = hasText(value, substring = true)
        if (compose.onAllNodes(match, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
            node(hasScrollToIndexAction()).performScrollToNode(match)
        }
        text(value).performScrollTo()
    }

    @Test fun prepareForReview() {
        check(gallery.person.isNotBlank() && gallery.place.isNotBlank())
    }

    @Test fun allReviewDestinationsAreReachableFromHome() = screen("com.gernalix.personalhub.MainActivity") {
        dismissUpdate()
        val grid = node(hasTestTag("home-grid"))
        for (target in listOf("People", "Timer", "Places", "Substances", "Finance", "Shipments", "Sex",
            "Notifications", "History", "Since when", "Countdown")) {
            grid.performScrollToNode(hasText(target))
            node(hasText(target)).assertIsDisplayed()
            if (target == "Timer") snap("home", false)
        }
        snap("home-more", false)
    }

    @Test fun finance() = screen("com.gernalix.personalhub.soldi.SoldiActivity") {
        link("Nordhavn Market")
        link("3718")
        snap("finance")
        node(hasContentDescription("Show products")).performClick()
        link("Oat milk")
        snap("products")
        link("Blueberries").performScrollTo()
        snap("items")
        link("Oat milk").performScrollTo().performClick()
        text("2 transactions · 2 products")
        snap("product-results", dialog=true)
        back()
        link("3718").performScrollTo().performClick()
        text("2 transactions · 5 products")
        snap("card-results", dialog=true)
        back()
        more("Cards")
        link("0524")
        snap("cards")
    }

    @Test fun sharedDay() = screen("com.gernalix.personalhub.soldi.SoldiActivity") {
        link("Nordhavn Market")
        // The date sits inside a clickable card. Invoke the date's own action
        // after the shared day index has made the label interactive.
        val day = hasText(gallery.lastPurchaseDay.dayOfMonth.toString()) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        node(day).performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        val inDay = hasAnyAncestor(isDialog())
        val records = node(inDay and hasScrollToIndexAction())
        val shipments = node(inDay and hasText("Shipments · 4") and hasClickAction())
        val travel = inDay and hasText("Travel case")
        node(travel).assertIsDisplayed()
        node(inDay and hasText("#essentials")).assertIsDisplayed()
        node(inDay and hasText("#home")).assertIsDisplayed()
        snap("same-day", dialog = true)
        shipments.performClick()
        compose.onAllNodes(travel, useUnmergedTree = true).assertCountEquals(0)
        val timer = node(inDay and hasText("Timer · 2") and hasClickAction())
        node(inDay and hasText("Design review")).assertIsDisplayed()
        timer.performClick()
        node(inDay and hasText("Finance ·", substring = true)).assertIsDisplayed()
        snap("same-day-collapsed", dialog = true)
        shipments.performClick()
        node(travel).assertIsDisplayed()
        compose.onAllNodes(inDay and hasText("Design review"), useUnmergedTree = true).assertCountEquals(0)
        timer.performClick()
        records.performScrollToNode(hasText("Finance ·", substring = true))
        node(inDay and hasText("Finance ·", substring = true)).assertIsDisplayed()
        snap("same-day-finance", dialog = true)
    }

    @Test fun people() = record(HubEntityRef("people","person",gallery.person)) {
        skipContactsPermission()
        text("Marta Rossi")
        snap("people",false)
        more()
        link("+1")
        link("example.org")
        link("You started")
        link("WhatsApp · Confirmed").performScrollTo().performClick()
        text("People · 2")
        text("Elia Conti")
        snap("people-platform",dialog=true)
        back()
        scrollTo("Nationality")
        snap("people-fields",false)
        scrollTo("Photography")
        link("Photography")
        link("Interests")
        snap("people-custom",false)
    }

    @Test fun contacts() = screen("com.supercontacts.app.MainActivity") {
        skipContactsPermission()
        dismissUpdate()
        val name = hasText("Marta Rossi") or (hasText("Marta") and hasAnySibling(hasText("Rossi")))
        val list = node(hasScrollToIndexAction())
        list.performScrollToNode(name)
        node(name).assertIsDisplayed()
        snap("contacts")
    }

    @Test fun places() = record(HubEntityRef("places","place",gallery.place)) {
        link("Århusgade")
        snap("place")
        more()
        link("Havn & Co.")
        link("2150")
        link("Capital Region")
        snap("place-fields")
        link("Århusgade").performClick()
        text("Canal Market")
        snap("street-results",false,true)
    }

    @Test fun placeRoutes() = record(HubEntityRef("places","place",gallery.place)) {
        more("Routes and check-ins")
        link("Bicycle").performScrollTo().performClick()
        text("Places · 4")
        snap("place-route", dialog = true)
        back()
        link("Matched").performScrollTo().performClick()
        text("Places · 8")
        snap("place-attempt", dialog = true)
    }

    @Test fun visits() = screen("com.gernalix.luoghi.MainActivity") {
        more("Visits")
        link("Linden Studio")
        link("Nordhavn Market")
        snap("visits")
        val market = hasAnyDescendant(hasText("Nordhavn Market"))
        node(hasText("Details") and hasAnyAncestor(market and hasClickAction())).performClick()
        link("45 min").performScrollTo().performClick()
        text("Places · 4")
        snap("visit-length", dialog = true)
    }

    @Test fun placesList() = screen("com.gernalix.luoghi.MainActivity") {
        text("Nordhavn Market")
        snap("places")
    }

    @Test fun timer() = screen("com.example.multitimetracker.MainActivity") {
        compose.waitForIdle()
        linkOrSkipReminder()
        link("Harbour gardens")
        linkOrSkipReminder()
        snap("timer")
        more()
        link("Marta Rossi")
        snap("timer-fields")
    }

    @Test fun chains() = screen("com.example.multitimetracker.MainActivity") {
        compose.waitForIdle()
        linkOrSkipReminder()
        node(hasContentDescription("Open navigation drawer")).performClick()
        more("Chains")
        link("Design review")
        linkOrSkipReminder()
        snap("chains")
        // A zero-width closed drawer used to absorb this first touch after navigation.
        compose.onNodeWithContentDescription("Close navigation menu").assertDoesNotExist()
        node(hasText("Details") and hasAnyAncestor(hasClickAction())).assertIsDisplayed().performTouchInput { click() }
        node(hasText("Hide details")).assertIsDisplayed()
        val domain = node(hasClickAction() and hasText("studio.example.org"))
        domain.performScrollTo()
        snap("chains-fields")
        domain.performClick()
        node(hasAnyAncestor(isDialog()) and hasText("Poster layout"))
        snap("chain-domain", dialog = true)
    }

    @Test fun alerts() = screen("com.example.multitimetracker.AlertsActivity",
        android.net.Uri.parse("personalhub://module/alerts?alerts=timer")) {
        link("In-app notification")
        linkOrSkipReminder()
        snap("alerts")
        link("On trigger").performScrollTo().performClick()
        text("Timer · 2")
        snap("alert-related", dialog = true)
    }

    @Test fun events() = screen("com.example.multitimetracker.MainActivity") {
        compose.waitForIdle()
        linkOrSkipReminder()
        // Use the same readiness signal as the Timer test. The first
        // snapshot can otherwise replace a tab just opened during startup.
        link("Harbour gardens")
        waitForTags()
        linkOrSkipReminder()
        more("Events")
        text("Design review")
        linkOrSkipReminder()
        snap("events-top", requireTags = false)
        val buttonMenu = hasContentDescription("Button actions") and hasClickAction() and
            hasAnyAncestor(hasText("Design review"))
        compose.waitUntil(15_000) {
            compose.onAllNodes(buttonMenu).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        // The small menu icon and the tile have overlapping touch bounds.
        compose.onNode(buttonMenu).performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.waitForIdle()
        compose.onNode(buttonMenu).performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
        val popup = hasAnyAncestor(isPopup())
        node(popup and hasText("Related events")).assertIsDisplayed()
        waitForTags()
        node(hasText("Related events")).performClick()
        node(hasAnyAncestor(isDialog()) and hasText("Timer · 2")).assertIsDisplayed()
        snap("button-events", dialog = true)
        back()
        scrollTo("In person")
        link("Concept")
        snap("events")
        more()
        link("Studio morning").performScrollTo()
        snap("events-fields")
    }

    @Test fun counters() = screen("com.gernalix.personalhub.SinceWhenActivity") {
        link("Marta Rossi")
        snap("counters")
    }

    @Test fun countdown() = screen("com.gernalix.personalhub.MainActivity") {
        dismissUpdate()
        node(hasTestTag("home-grid")).performScrollToNode(hasText("Countdown"))
        node(hasText("Countdown")).performClick()
        link("Marta Rossi")
        snap("countdown")
    }

    @Test fun shipments() = screen("com.gernalix.personalhub.shipments.ShipmentsActivity") {
        link("GLS")
        snap("shipments")
        more()
        link("Home pharmacy")
        snap("shipments-fields")
        link("Home pharmacy").performClick()
        text("Shipments · 2")
        snap("order-results",false,true)
        back()
        text("Travel case").performClick()
        text("Shipment details")
        link("GLS")
        link("Ready for pickup")
        link("Home pharmacy")
        link("Canal Market")
        link("gls.dk")
        snap("parcel")
        link("GLS").performClick()
        text("Shipments · 2")
        text("Careva refill")
        snap("parcel-carrier", dialog = true)
        back()
        link("orders@example.org").performClick()
        text("Kitchen textiles & ceramics")
        back()
        scrollTo("Handed to carrier")
        link("On the way").performClick()
        text("Shipments · 4")
        snap("parcel-history", dialog = true)
        back()
        scrollTo("Edit shipment")
        more("Edit shipment")
        text("Save shipment")
    }

    @Test fun orders() = screen("com.gernalix.personalhub.shipments.ShipmentsActivity") {
        more("Orders")
        link("Home pharmacy")
        snap("orders")
        link("Home pharmacy").performClick()
        text("Shipments · 2")
        snap("order-parcels",dialog=true)
    }

    @Test fun encounters() = screen("com.gernalix.personalhub.sesso.SessoActivity") {
        link("Elia Conti")
        snap("encounters")
        more()
        link("No pain")
        snap("encounter-fields")
        link("No pain").performScrollTo()
        snap("encounter-more",false)
    }

    @Test fun substances() = screen("com.gernalix.sostanze.MainActivity") {
        more("Home")
        link("Careva")
        snap("substances")
        more("Stock")
        link("Careva")
        snap("stock")
        more()
        snap("stock-fields")
        more("Prescriptions")
        link("Sofie Holm")
        snap("prescriptions")
        more("Interactions")
        more()
        link("1 hour before")
        link("2 hours after")
        compose.onAllNodesWithText("Previous value").assertCountEquals(0)
        compose.onAllNodesWithText("New value").assertCountEquals(0)
        snap("rules")
        link("1 hour before").performClick()
        node(hasAnyAncestor(isDialog()) and hasText("Substances · 2")).assertIsDisplayed()
        snap("interaction-before", dialog = true)
    }

    private val archive = "com.gernalix.personalhub.notifications.capsules.archive.NotificationsActivity"

    @Test fun notifications() = screen(archive) {
        text("sketches")
        snap("notifications")
        scrollTo("Lunch at the studio")
        snap("notices")
        node(hasScrollToIndexAction()).performScrollToIndex(0)
        more("Conversations")
        // The archive also contains this title. Wait for the conversations page
        // and its asynchronous link lookup before scrolling past the first row.
        text("All people").assertIsDisplayed()
        link("Copenhagen books").assertIsDisplayed()
        val title = hasText("Harbour gardens") and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        node(hasScrollToIndexAction()).performScrollToNode(title)
        link("Harbour gardens").performScrollTo().assertIsDisplayed()
        snap("conversations")
    }

    @Test fun notificationText() = screen(archive) {
        val phrase = "Marta\u00a0Rossi"
        val title = text(phrase).performScrollTo()
        val results = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        val first = layout.layoutInput.text.text.indexOf(phrase)
        check(layout.getLineForOffset(first) == layout.getLineForOffset(first + phrase.lastIndex))
        val bounds = layout.getBoundingBox(first + 2)
        title.performTouchInput { click(bounds.center) }
        node(hasText("Marta Rossi"))
        text("Bring the sketches")
        snap("notification-name", dialog = true)
        back()
        val body = text("Bring the sketches").performScrollTo()
        val textResults = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(textResults) }
        val bodyLayout = textResults.single()
        val word = bodyLayout.layoutInput.text.text.indexOf("sketches")
        val box = bodyLayout.getBoundingBox(word + 3)
        body.performTouchInput { click(box.center) }
        node(hasText("sketches"))
        text("The revised sketches")
        snap("notification-word", dialog = true)
    }

    @Test fun reminders() = screen(archive) {
        more("PH reminders")
        link("Careva")
        snap("reminders",dialog=true)
    }

    @Test fun history() = screen("com.gernalix.personalhub.HubDeepLinkActivity",HubDeepLinkContract.moduleHistoryUri("people")) {
        node(hasTestTag("history-details"))
        snap("history")
        node(hasTestTag("history-details")).performClick()
        link("People")
        snap("history-fields")
    }
}
