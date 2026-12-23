package com.gernalix.sostanze

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.personalhub.core.hubcontext.HubValueBuilder
import com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput
import com.gernalix.personalhub.core.hubcontext.parseHubDateTime
import com.gernalix.personalhub.core.ui.HubTimeFormat
import com.gernalix.sostanze.data.IntakeEditOutcome
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.hub.loadSubstanceValues
import com.gernalix.sostanze.hub.substanceRef
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// Keep the Activity and its process-wide database startup state in a separate sandbox.
@Config(
    sdk = [35],
    application = Application::class,
    instrumentedPackages = ["com.gernalix.personalhub.core.database.capsules.identity"],
)
class IntakeLinkNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After fun resetDatabase() {
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = false)
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun doseLinksMatchTheTotalTakenAcrossOldAndNewEntries() {
        seedIntake(legacy = true)
        val dao = PersonalHubDatabase.get(context).dao()
        val old = runBlocking { dao.recentIntakes().single() }
        fun index() = HubValueBuilder().apply { loadSubstanceValues(context) }.build()
        val oldRef = substanceRef("intake", old.id)
        val initial = index()
        val dose = requireNotNull(initial.field(oldRef, "dose"))
        assertEquals("5 mg", dose.label)
        assertTrue(!initial.repeated(dose))
        val savedId = runBlocking {
            val saved = SostanzeRepository(PersonalHubDatabase.get(context))
                .recordChosenDose(old.substanceId, 5.0, "mg", "five-milligrams")
            (saved as com.gernalix.sostanze.data.IntakeOutcome.Recorded).id
        }
        val updated = index()
        assertTrue(updated.repeated(dose))
        assertEquals(setOf(updated.canonical(oldRef), updated.canonical(substanceRef("intake", savedId))),
            updated.matches(dose.key).map { it.ref }.toSet())
        assertTrue(runBlocking { SostanzeRepository(PersonalHubDatabase.get(context)).undoIntakes(listOf(savedId)) })
        assertTrue(!index().repeated(dose))
    }

    @Test fun existingActivitySwitchesModesAndReopensTheEditorForTheSameIntake() {
        val uri = seedIntake()
        val view = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri)
        val edit = Intent(view).putExtra(HubDeepLinkContract.EXTRA_ACTION, HubDeepLinkContract.ACTION_EDIT)

        Robolectric.buildActivity(MainActivity::class.java, view).setup().use { activity ->
            waitForDetail()

            compose.runOnIdle { activity.newIntent(edit) }
            waitForEditor()

            compose.runOnIdle { activity.newIntent(Intent(view)) }
            waitForDetail()

            val historyEdit = Intent(edit).setAction(Intent.ACTION_EDIT)
                .setData(uri.buildUpon().appendQueryParameter("history_request", "first").build())
            compose.runOnIdle { activity.newIntent(historyEdit) }
            waitForEditor()
            compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
            compose.onNodeWithTag("intake-editor").assertDoesNotExist()

            val reopened = Intent(historyEdit)
                .setData(uri.buildUpon().appendQueryParameter("history_request", "second").build())
            compose.runOnIdle { activity.newIntent(reopened) }
            waitForEditor()
        }
    }

    @Test fun aRejectedStockMovementKeepsTheIntakeDraftAndAllowsRetry() {
        val uri = seedIntake()
        val db = PersonalHubDatabase.get(context)
        val dao = db.dao()
        val original = runBlocking { dao.recentIntakes().single() }
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER reject_fixture_intake_edit BEFORE INSERT ON stock_adjustments
            WHEN NEW.note LIKE 'edit intake:%'
            BEGIN SELECT RAISE(ABORT, 'Fixture stock movement rejected'); END
            """.trimIndent(),
        )
        val edit = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_EDIT).setData(uri)
        Robolectric.buildActivity(MainActivity::class.java, edit).setup().use {
            waitForEditor()
            val dose = compose.onNodeWithTag("intake-editor-dose")
            dose.performTextReplacement("8")
            val save = context.getString(R.string.save)
            compose.onNodeWithText(save).performClick()
            val error = context.getString(R.string.intake_edit_save_failed)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText(save) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            dose.assertTextContains("8")
            runBlocking {
                assertEquals(original, dao.intakeById(original.id))
                assertEquals(15.0, requireNotNull(dao.substanceById(original.substanceId)).stockCurrent, 0.0)
                assertTrue(dao.observeStockAdjustments().first().isEmpty())
            }

            sqlite.execSQL("DROP TRIGGER reject_fixture_intake_edit")
            compose.onNodeWithText(save).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isEmpty() }
            runBlocking {
                val saved = requireNotNull(dao.intakeById(original.id))
                assertEquals(original.copy(dose = 3.2, appliedStockDelta = -8.0), saved)
                assertEquals(12.0, requireNotNull(dao.substanceById(original.substanceId)).stockCurrent, 0.0)
                val movement = dao.observeStockAdjustments().first().single()
                assertEquals(-3.0, movement.delta, 0.0)
                assertEquals(12.0, movement.resultingStock, 0.0)
            }
        }
    }

    @Test fun aLegacyIntakeShowsItsActualDateAndADoseOnlyEditKeepsBothTimestamps() {
        val uri = seedIntake(legacy = true)
        val db = PersonalHubDatabase.get(context)
        val dao = db.dao()
        val original = runBlocking { dao.recentIntakes().single() }
        val view = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri)
        Robolectric.buildActivity(MainActivity::class.java, view).setup().use { activity ->
            waitForDetail()
            val date = HubTimeFormat.pattern(original.timestampMs, "d/M/yy - HH:mm")
            compose.onNodeWithTag("intake-detail-time").assertTextContains(date)

            compose.runOnIdle { activity.newIntent(Intent(view).setAction(Intent.ACTION_EDIT)) }
            waitForEditor()
            compose.onNodeWithTag("intake-editor-time").assertTextContains(formatHubDateTimeInput(original.timestampMs))
            compose.onNodeWithTag("intake-editor-dose").performTextReplacement("6")
            compose.onNodeWithText(context.getString(R.string.save)).performClick()
            waitForEditorToClose()
            assertEquals(
                original.copy(dose = 2.4, appliedStockDelta = -6.0),
                runBlocking { dao.intakeById(original.id) },
            )
        }
    }

    @Test fun anOlderDraftCannotOverwriteAnotherEditOfTheSameIntake() {
        val uri = seedIntake()
        val db = PersonalHubDatabase.get(context)
        val dao = db.dao()
        val original = runBlocking { dao.recentIntakes().single() }
        val edit = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_EDIT).setData(uri)
        Robolectric.buildActivity(MainActivity::class.java, edit).setup().use { activity ->
            waitForEditor()
            val current = runBlocking {
                assertEquals(
                    IntakeEditOutcome.Updated,
                    SostanzeRepository(db).editIntake(original.id, original.timestampMs, 3.5),
                )
                requireNotNull(dao.intakeById(original.id))
            }
            compose.onNodeWithTag("intake-editor-dose").performTextReplacement("4")
            val save = context.getString(R.string.save)
            compose.onNodeWithText(save).performClick()
            val conflict = context.getString(R.string.intake_edit_changed)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(conflict).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText(save) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("intake-editor-dose").assertTextContains("4")
            runBlocking {
                assertEquals(current, dao.intakeById(original.id))
                assertEquals(13.0, requireNotNull(dao.substanceById(original.substanceId)).stockCurrent, 0.0)
                assertEquals(1, dao.observeStockAdjustments().first().size)
            }

            val reopened = Intent(edit).setData(uri.buildUpon().appendQueryParameter("history_request", "latest").build())
            compose.runOnIdle { activity.newIntent(reopened) }
            waitForEditor(dose = "7")
            val editedTime = formatHubDateTimeInput(original.timestampMs + 3_600_000L)
            val expectedTime = parseHubDateTime(editedTime)
            compose.onNodeWithTag("intake-editor-time").performTextReplacement(editedTime)
            compose.onNodeWithText(save).performClick()
            waitForEditorToClose()
            runBlocking {
                assertEquals(
                    current.copy(timestampMs = expectedTime, timestampUtc = expectedTime),
                    dao.intakeById(original.id),
                )
                assertEquals(1, dao.observeStockAdjustments().first().size)
            }
        }
    }

    private fun seedIntake(legacy: Boolean = false): Uri = runBlocking {
        resetDatabase()
        val dao = PersonalHubDatabase.get(context).dao()
        val substanceId = dao.insertSubstance(
            SubstanceEntity(
                name = "Fixture supplement",
                canonicalName = "fixture supplement",
                type = "integratore",
                stockCurrent = 15.0,
                stockUnit = "mg",
                dosePerIntake = 2.0,
                doseUnit = "mg",
                dailyFrequency = 1,
                startEpochDay = 20_000,
            ),
        )
        val timestamp = 1_735_689_600_123L
        val intakeId = dao.insertIntake(
            IntakeEventEntity(
                substanceId = substanceId,
                timestampMs = timestamp,
                timestampUtc = if (legacy) 0 else timestamp,
                dose = 2.0,
                doseUnit = "mg",
                quantity = 2.5,
                appliedStockDelta = -5.0,
            ),
        )
        val canonicalId = CanonicalIdentityCapsule(context).canonicalId("intake_events", intakeId)
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)
        HubDeepLinkContract.moduleUri("substances", "intakeId" to canonicalId)
    }

    private fun waitForDetail() {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("intake-detail").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitForEditor(dose: String = "5") {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("intake-detail").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("intake-editor-dose").assertTextContains(dose)
    }

    private fun waitForEditorToClose() {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isEmpty() }
    }
}
