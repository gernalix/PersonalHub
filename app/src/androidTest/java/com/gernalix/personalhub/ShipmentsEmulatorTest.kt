package com.gernalix.personalhub

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.shipments.api.ShipmentsRuntime
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class ShipmentsEmulatorTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun isolatedEmulator() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.MODEL.contains("sdk", true) || Build.HARDWARE in setOf("goldfish", "ranchu"))
    }

    private fun parcelCount(title: String): Int =
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query("""
            SELECT count(*) FROM hub_preferences, json_each(json_extract(hub_preferences.json, '$.shipments'))
            WHERE namespace='shipments.v1' AND json_extract(json_each.value, '$.title')=?
        """.trimIndent(), arrayOf(title)).use { it.moveToFirst(); it.getInt(0) }

    private fun text(label: String) = compose.onNodeWithText(label)
    private fun waitFor(label: String) = compose.waitUntil(25_000) {
        runCatching { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }

    @Test fun homeManualCreationFilterEditingAndDeletionPersistWithoutGmail() {
        val title = "Pacco manuale QA ${System.nanoTime()}"
        val renamed = "$title aggiornato"
        compose.waitUntil(25_000) {
            runCatching { compose.onAllNodesWithTag("home-search").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
        compose.onNodeWithTag("home-search").performTextReplacement("Shipments")
        compose.onNode(hasText("Shipments") and hasClickAction() and !hasSetTextAction()).performClick()
        waitFor("New shipment")
        text("New shipment").performClick()
        compose.onNode(hasText("Shipment name") and hasSetTextAction()).performTextReplacement(title)
        text("Status · Status unconfirmed").performClick()
        text("On the way").performClick()
        text("Save shipment").performClick()
        waitFor(title)
        assertEquals(1, parcelCount(title))
        compose.onNode(hasText("On the way") and hasText(title)).assertExists()
        compose.onNode(hasText("On the way") and hasClickAction() and !hasText(title)).performClick()
        text(title).assertExists().performClick()
        waitFor("Edit shipment")
        text("Edit shipment").performScrollTo().performClick()
        compose.onNode(hasText("Shipment name") and hasSetTextAction()).performTextReplacement(renamed)
        text("Save shipment").performClick()
        waitFor(renamed)
        assertEquals(1, parcelCount(renamed))
        assertEquals(0, parcelCount(title))
        text(renamed).performClick()
        waitFor("Edit shipment")
        text("Edit shipment").performScrollTo().performClick()
        waitFor("Delete shipment")
        text("Delete shipment").performScrollTo().performClick()
        text("Delete").performClick()
        waitFor("No shipment for this filter")
        assertEquals(0, parcelCount(renamed))
    }

    @Test fun authenticatedGmailFieldsPersistOnceAndRevocationCancelsActualNotification() {
        val profile = DatabaseProfiles.activeProfileId(context)
        val account = "shipment-qa@example.invalid"
        val id = "fixture-${System.nanoTime()}"
        val tracking = System.nanoTime().toString().takeLast(12)
        val marker = "CORPO NON PERSISTITO $id"
        val received = Instant.now()
        fun ingest(available: Boolean) {
            val batch = ShipmentsRuntime.beginGmailImport(context, profile, account)
            if (available) batch.accept(id, "parcel@dao.as", "Din pakke er klar til afhentning",
                "Pakkenummer: $tracking\n$marker", "dao.as", received, null)
            batch.commit(if (available) emptySet() else setOf(id))
            batch.afterCommit()
        }
        ingest(true)
        ingest(true)
        val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
        val raw = db.query("SELECT json FROM hub_preferences WHERE namespace='shipments.v1'").use {
            assertTrue(it.moveToFirst()); it.getString(0)
        }
        assertFalse(raw.contains(marker))
        val rows = JSONObject(raw).getJSONArray("shipments")
        val matches = (0 until rows.length()).map(rows::getJSONObject).filter { it.getJSONArray("tracking").toString().contains(tracking) }
        val parcel = matches.single()
        assertEquals("PICKUP", parcel.getString("status"))
        assertEquals(1, parcel.getJSONArray("events").length())
        val manager = context.getSystemService(NotificationManager::class.java)
        val tagPrefix = "shipment/$profile/${parcel.getString("id")}/pickup/"
        fun published() = manager.activeNotifications.any { it.tag?.startsWith(tagPrefix) == true }
        compose.waitUntil(25_000) { published() }
        ingest(false)
        compose.waitUntil(10_000) { !published() }
    }
}
