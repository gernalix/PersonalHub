package com.gernalix.sostanze

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.data.toPlan
import com.gernalix.sostanze.domain.SostanzeEngine
import com.gernalix.sostanze.ui.HomeScreen
import com.gernalix.sostanze.ui.CustomDoseDialog
import com.gernalix.sostanze.ui.positiveDose
import com.gernalix.sostanze.data.IntakeOutcome
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.sostanze.data.CostChoice
import com.gernalix.sostanze.data.DoctorChoice
import com.gernalix.sostanze.data.PrescriptionEditOutcome
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.ui.PrescriptionCreateDialog
import com.gernalix.sostanze.ui.PrescriptionEditDialog
import com.gernalix.sostanze.ui.PrescriptionUi
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrescriptionDialogsTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun changedQueriesCancelObsoleteDoctorAndCostLookups() {
        val oldDoctorStarted = AtomicBoolean()
        val oldDoctorCancelled = AtomicBoolean()
        val oldCostStarted = AtomicBoolean()
        val oldCostCancelled = AtomicBoolean()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                MaterialTheme {
                    PrescriptionCreateDialog(
                        initialName = "Original",
                        suggestions = emptyList(),
                        loadPreviousPrescription = { null },
                        searchDoctors = { query ->
                            if (query == "old doctor") {
                                oldDoctorStarted.set(true)
                                try { awaitCancellation() } finally { oldDoctorCancelled.set(true) }
                            }
                            listOf(DoctorChoice(2, "Current doctor result"))
                        },
                        searchCosts = { query ->
                            if (query == "Original") {
                                oldCostStarted.set(true)
                                try { awaitCancellation() } finally { oldCostCancelled.set(true) }
                            }
                            listOf(CostChoice(2, "Current cost result", "12.00", 1_000))
                        },
                        onDismiss = {},
                        onSave = { _, _ -> },
                    )
                }
            }
            compose.waitUntil(5_000) { oldCostStarted.get() }
            compose.onNodeWithTag("prescription-create-name").performTextReplacement("Latest")
            compose.waitUntil(5_000) { oldCostCancelled.get() && hasText("Current cost result") }

            val doctor = compose.onNodeWithTag("prescription-create-doctor-search").performScrollTo()
            doctor.performTextReplacement("old doctor")
            compose.waitUntil(5_000) { oldDoctorStarted.get() }
            doctor.performTextReplacement("new doctor")
            compose.waitUntil(5_000) { oldDoctorCancelled.get() && hasText("Current doctor result") }
            doctor.performTextReplacement("")
            compose.onNodeWithText("Current doctor result").assertDoesNotExist()
        }
    }

    @Test fun editingAFieldCancelsPendingPrefillAndAnotherSelectionStillWorks() {
        val oldPrefillStarted = AtomicBoolean()
        val oldPrefillCancelled = AtomicBoolean()
        val context = ApplicationProvider.getApplicationContext<Application>()
        lateinit var finishSave: (Boolean) -> Unit
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                MaterialTheme {
                    PrescriptionCreateDialog(
                        initialName = "Fixture",
                        suggestions = listOf("Fixture one", "Fixture two"),
                        loadPreviousPrescription = { name ->
                            if (name == "Fixture one") {
                                oldPrefillStarted.set(true)
                                try { awaitCancellation() } finally { oldPrefillCancelled.set(true) }
                            }
                            PrescriptionEntity(substanceId = 2, prescriptionEpochDay = 1,
                                quantityPrescribed = 24.0, refillEveryMonths = 1, packageDoseCount = 24, doseMg = 2.12345)
                        },
                        searchDoctors = { emptyList() },
                        searchCosts = { emptyList() },
                        onDismiss = {},
                        onSave = { draft, finish ->
                            assertEquals(2.12345, draft.doseMg, 0.0)
                            finishSave = finish
                        },
                    )
                }
            }
            val name = compose.onNodeWithTag("prescription-create-name")
            selectSuggestion("Fixture one")
            name.assertTextContains("Fixture one")
            compose.waitUntil(5_000) { oldPrefillStarted.get() }
            val packages = compose.onNodeWithTag("prescription-create-packages")
            packages.performTextReplacement("32")
            compose.waitUntil(5_000) { oldPrefillCancelled.get() }
            packages.assertTextContains("32")

            name.performTextReplacement("Fixture")
            selectSuggestion("Fixture two")
            name.assertTextContains("Fixture two")
            packages.assertTextContains("24")
            val perDay = compose.onNodeWithText(context.getString(R.string.prescription_per_day)).performScrollTo()
            perDay.assertIsSelected()
            val perWeek = compose.onNodeWithText(context.getString(R.string.prescription_per_week))
            perWeek.performSemanticsAction(SemanticsActions.OnClick) { it() }
            perWeek.assertIsSelected()
            perDay.performSemanticsAction(SemanticsActions.OnClick) { it() }
            perDay.assertIsSelected()
            val save = compose.onNodeWithText(context.getString(R.string.save))
            save.performSemanticsAction(SemanticsActions.OnClick) { it() }
            save.assertIsNotEnabled()
            compose.runOnIdle { finishSave(false) }
            compose.onNodeWithText(context.getString(R.string.prescription_save_failed)).assertExists()
            save.assertIsEnabled()
            packages.assertTextContains("24")
        }
    }

    private fun selectSuggestion(label: String) {
        compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    @Test fun editKeepsExactDoseAndShowsConflictWithoutClosingTheDraft() {
        val day = LocalDate.of(2026, 11, 20)
        val original = PrescriptionEntity(id = 1, substanceId = 2, prescriptionEpochDay = day.toEpochDay(),
            orderEpochDay = day.toEpochDay(), quantityPrescribed = 12.0, refillEveryMonths = 1,
            packageDoseCount = 12, remainingDoses = 8, doseMg = 2.12345)
        val dismissed = AtomicBoolean()
        lateinit var finishSave: (PrescriptionEditOutcome) -> Unit
        val context = ApplicationProvider.getApplicationContext<Application>()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                MaterialTheme {
                    PrescriptionEditDialog(
                        row = PrescriptionUi(original, "Fixture medicine", day),
                        searchDoctors = { emptyList() },
                        searchCosts = { emptyList() },
                        onDismiss = { dismissed.set(true) },
                        onSave = { initial, edited, finish ->
                            assertEquals(original, initial)
                            assertEquals(original, edited)
                            finishSave = finish
                        },
                    )
                }
            }
            val save = compose.onNodeWithText(context.getString(R.string.save))
            save.performSemanticsAction(SemanticsActions.OnClick) { it() }
            save.assertIsNotEnabled()
            compose.runOnIdle { finishSave(PrescriptionEditOutcome.Changed) }
            compose.onNodeWithText(context.getString(R.string.prescription_save_changed)).assertExists()
            compose.onNodeWithTag("prescription-editor").assertExists()
            assertFalse(dismissed.get())
        }
    }

    @Test fun customDoseUsesTheRealUnitAndAcceptsFractionsWithoutRecordingTwice() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val plan = SubstanceEntity(id = 7, name = "Fixture", canonicalName = "fixture",
            type = SubstanceTypes.FARMACO, stockCurrent = 24.0, stockUnit = "mg", dosePerIntake = 4.125,
            doseUnit = "mg", dailyFrequency = 0, startEpochDay = LocalDate.now().toEpochDay()).toPlan()
        var requested = 0.0
        var sendCount = 0
        var completion: ((IntakeOutcome) -> Unit)? = null
        var dismissed = false
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                MaterialTheme {
                    CustomDoseDialog(plan, { dismissed = true }) { amount, _, done ->
                        requested = amount
                        sendCount++
                        completion = done
                    }
                }
            }
            val field = compose.onNodeWithTag("intake-new-dose")
            field.assertTextContains("4.125")
            field.assertTextContains(context.getString(R.string.dose_amount,"mg"))
            val record = compose.onNodeWithTag("intake-record")
            field.performTextReplacement("0")
            record.assertIsNotEnabled()
            field.performTextReplacement("")
            record.assertIsNotEnabled()
            field.performTextReplacement("2,375")
            record.performSemanticsAction(SemanticsActions.OnClick) { it() }
            record.assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(2.375, requested, 0.0)
                assertEquals(1, sendCount)
                requireNotNull(completion)(IntakeOutcome.Blocked("Another substance",1L))
            }
            field.assertTextContains("2,375")
            compose.onNodeWithText(context.getString(R.string.intake_blocked)).assertExists()
            assertFalse(dismissed)
            record.assertIsEnabled()
            record.performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.runOnIdle {
                requireNotNull(completion)(IntakeOutcome.Recorded(1))
                assertEquals(true, dismissed)
            }
        }
        listOf("", "0", "-5", "1e9", "2.3.4", "1,2.3", "Infinity", "NaN", "1 mg").forEach {
            assertEquals(null, it.positiveDose())
        }
        assertEquals(0.125, requireNotNull(".125".positiveDose()), 0.0)
    }

    @Test fun homeMenuPassesTheFullCanonicalSubstanceToTheEditor() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val entity = SubstanceEntity(id = 7, name = "Fixture", canonicalName = "fixture", canonicalId = "fixture-canonical",
            type = SubstanceTypes.FARMACO, stockCurrent = 24.0, stockUnit = "mg", dosePerIntake = 4.0,
            doseUnit = "mg", dailyFrequency = 0, startEpochDay = LocalDate.now().toEpochDay())
        val plan = entity.toPlan()
        val state = SostanzeEngine.doseState(plan, emptyList(), emptyList(), listOf(plan), System.currentTimeMillis())
        var edited: SubstanceEntity? = null
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                MaterialTheme {
                    HomeScreen(substancesById = mapOf(entity.id to entity), states = listOf(state), macros = emptyList(),
                        query = "", onQueryChange = {}, tags = emptyList(), selectedTagIds = emptySet(), noTags = false,
                        onToggleTag = {}, onToggleNoTags = {}, onRecord = {}, onChooseDose = {}, onMacro = {}, onUndo = {},
                        onEdit = { edited = it }, onRestore = {}, onStock = {}, onHistory = {}, onRandomAlerts = {},
                        sinceWhenSources = emptyMap(), onCreateSinceWhen = {})
                }
            }
            compose.onNodeWithText(context.getString(R.string.no_daily_dose_plan)).assertExists()
            compose.onNodeWithTag("dose-menu-7").performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.onNodeWithText(context.getString(R.string.edit)).performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.runOnIdle { assertEquals(entity, edited) }
        }
    }

    private fun hasText(value: String) = compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
}
