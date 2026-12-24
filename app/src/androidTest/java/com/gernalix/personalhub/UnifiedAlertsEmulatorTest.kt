package com.gernalix.personalhub

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import com.gernalix.personalhub.shipments.api.ShipmentsRuntime
import com.gernalix.sostanze.data.SubstanceEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UnifiedAlertsEmulatorTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun allIncludesPersistedRemindersAndFiltersOpenTheirEditors() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]{3}")))
        check(Build.MODEL.contains("sdk", true) || Build.HARDWARE in setOf("goldfish", "ranchu"))

        val suffix = System.nanoTime().toString().takeLast(10)
        val financeTitle = "Movimento QA $suffix"
        val substanceTitle = "Sostanza QA $suffix"
        val now = Instant.now()
        runBlocking {
            val db = PersonalHubDatabase.get(context)
            FinanceCapsule(db).saveTransaction(TransactionDraft(
                transactionUuid = UUID.randomUUID().toString(), title = financeTitle, amount = "-1",
                reminderAt = now.plusSeconds(1800).toString(),
            ))
            db.dao().insertSubstance(SubstanceEntity(
                name = substanceTitle, canonicalName = substanceTitle.lowercase(), type = "integratore",
                stockCurrent = 10.0, stockUnit = "dose", dosePerIntake = 1.0, doseUnit = "dose",
                dailyFrequency = 1, startEpochDay = LocalDate.now().toEpochDay(),
            ))
        }
        val arrival = LocalDate.now(ZoneId.of("Europe/Copenhagen")).plusDays(2)
        val parcel = JSONObject().put("@type", "ParcelDelivery").put("trackingNumber", suffix)
            .put("expectedArrivalUntil", arrival.toString())
        val batch = ShipmentsRuntime.beginGmailImport(context, DatabaseProfiles.activeProfileId(context), "qa@example.invalid")
        batch.accept("unified-$suffix", "parcel@dao.as", "Forsendelse", "", "dao.as", now, parcel)
        batch.commit(emptySet())
        batch.afterCommit()

        val homeAlerts = context.getString(R.string.home_alerts)
        waitForTag("home-search")
        compose.onNodeWithTag("home-search").performTextReplacement(homeAlerts)
        compose.onNode(hasText(homeAlerts) and hasClickAction() and !hasSetTextAction()).performClick()

        waitForTag("unified-alert-center")
        compose.onNodeWithTag("alerts-up").assertExists()
        waitForTag("alerts-open-soldi")
        waitForTag("alerts-open-substances")
        waitForTag("alerts-open-shipments")

        compose.onNodeWithTag("alerts-filter-substances").performClick()
        waitForTag("alerts-open-substances")
        compose.onNodeWithTag("alerts-open-soldi").assertDoesNotExist()
        compose.onNodeWithTag("alerts-add").assertDoesNotExist()
        compose.onNode(hasText(substanceTitle)).assertExists()

        compose.onNodeWithTag("alerts-filter-soldi").performClick()
        waitForTag("alerts-open-soldi")
        compose.onNodeWithTag("alerts-open-shipments").assertDoesNotExist()
        compose.onNodeWithTag("alerts-add").assertDoesNotExist()
        compose.onNodeWithTag("alerts-open-soldi").performClick()
        waitForTag("soldi-transaction-editor")
        compose.onNode(hasText(financeTitle) and hasSetTextAction()).assertExists()
        // Soldi finishes on system Back. There may be no Compose root during the handoff.
        pressBack()
        waitForTag("alerts-filter-shipments")
        compose.onNodeWithTag("alerts-filter-shipments").performClick()
        waitForTag("alerts-open-shipments")
        compose.onNodeWithTag("alerts-open-substances").assertDoesNotExist()
        compose.onNodeWithTag("alerts-add").assertDoesNotExist()
        compose.onNodeWithTag("alerts-open-shipments").performClick()
        compose.waitUntil(25_000) {
            compose.onAllNodesWithText("Edit shipment").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNode(hasText("Edit shipment") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(25_000) {
            compose.onAllNodesWithText("Shipment name").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNode(hasText("dao parcel", ignoreCase = true) and hasSetTextAction()).assertExists()
        // The shipment editor first returns to the list. Only that screen owns the second Back.
        pressBack()
        compose.waitUntil(25_000) {
            compose.onAllNodesWithText("New shipment").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNode(hasText("New shipment") and hasClickAction()).assertExists()
        pressBack()
        waitForTag("unified-alert-center")
        compose.onNodeWithTag("alerts-up").performClick()
        waitForTag("home-search")
    }

    private fun pressBack() = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)

    private fun waitForTag(tag: String) = compose.waitUntil(25_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
}
