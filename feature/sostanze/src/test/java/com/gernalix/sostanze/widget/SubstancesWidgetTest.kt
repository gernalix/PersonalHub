package com.gernalix.sostanze.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTypes
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])

class SubstancesWidgetTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun configurationRestoresSearchAndSelectionAfterRecreation() = canonicalDatabase { _, repository ->
        val saved = runBlocking {
            save(repository, "Widget Alpha").also { save(repository, "Widget Beta") }
        }
        val widgetId = 81_002
        SubstancesWidgetPrefs.save(context, widgetId, saved)
        val intent = Intent(context, SubstancesWidgetConfigureActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)

        Robolectric.buildActivity(SubstancesWidgetConfigureActivity::class.java, intent).setup().use { activity ->
            val search = views(activity.get().window.decorView).filterIsInstance<EditText>().single()
            awaitUi("The widget selector finished loading") { search.isEnabled }
            assertEquals("Widget Alpha", views(activity.get().window.decorView)
                .filterIsInstance<RadioButton>().single { it.isChecked }.text.toString())
            search.setText("Beta")
            views(activity.get().window.decorView).filterIsInstance<RadioButton>().single().performClick()

            activity.recreate()

            val restoredSearch = views(activity.get().window.decorView).filterIsInstance<EditText>().single()
            awaitUi("The recreated widget selector finished loading") { restoredSearch.isEnabled }
            assertEquals("Beta", restoredSearch.text.toString())
            val restoredChoice = views(activity.get().window.decorView).filterIsInstance<RadioButton>().single()
            assertEquals("Widget Beta", restoredChoice.text.toString())
            assertTrue(restoredChoice.isChecked)
        }
    }

    @Test fun recreatingWidgetTapActivityDoesNotRecordAnotherIntake() = canonicalDatabase { db, repository ->
        val id = runBlocking { save(repository, "Widget Tap") }
        val widgetId = 81_003
        SubstancesWidgetPrefs.save(context, widgetId, id)
        val intent = Intent(context, SubstancesWidgetClickActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)

        Robolectric.buildActivity(SubstancesWidgetClickActivity::class.java, intent).setup().use { activity ->
            activity.recreate()
            awaitUi("The recreated widget tap reported the intake result") { activity.get().isFinishing }
            runBlocking {
                assertEquals(id, db.dao().recentIntakes().single().substanceId)
                assertEquals(8.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
            }
        }
    }

    @Test fun selectedSubstanceSurvivesWidgetPreferenceReloadAndRename() = database { db, repository ->
        val id = save(repository, "Widget Vitamin")
        SubstancesWidgetPrefs.save(context, 81_001, id)

        assertEquals(id, SubstancesWidgetPrefs.read(context, 81_001))

        val original = db.dao().substanceById(id)!!
        db.dao().updateSubstance(original.copy(name = "Widget Vitamin Renamed"))
        val choices = SubstancesWidgetPicker.choices(db.dao().allSubstances())
        assertEquals("Widget Vitamin Renamed", choices.single { it.substanceId == id }.title)
    }

    @Test fun widgetTapCreatesExactlyOneCanonicalIntakeAndPreservesZeroStockSemantics() = database { db, repository ->
        val id = save(repository, "Widget Zero", stock = 0.0)
        var exportRequests = 0

        val result = SubstancesWidgetTapRunner(repository) { exportRequests++ }.run(id)

        assertTrue(result is SubstancesWidgetTapResult.Recorded)
        assertEquals("Widget Zero", (result as SubstancesWidgetTapResult.Recorded).title)
        assertEquals(1, db.dao().recentIntakes().count { it.substanceId == id })
        assertEquals(0.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(0.0, db.dao().intakeById(result.intakeId)!!.appliedStockDelta, 0.0)
        assertEquals(1, exportRequests)
    }

    @Test fun unavailableTargetDoesNotRecordOrReportSuccess() = database { db, repository ->
        val id = save(repository, "Widget Archived")
        repository.archiveSubstance(id)
        var exportRequests = 0

        val result = SubstancesWidgetTapRunner(repository) { exportRequests++ }.run(id)

        assertEquals(SubstancesWidgetTapResult.Unavailable, result)
        assertEquals(0, db.dao().recentIntakes().count { it.substanceId == id })
        assertEquals(0, exportRequests)
    }

    @Test fun ignoredIntakeCannotConsumeStockOrReportSuccess() = database { db, repository ->
        val id = save(repository, "Widget ignored")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TEMP TRIGGER ignore_intake BEFORE INSERT ON intake_events BEGIN SELECT RAISE(IGNORE); END"
        )
        var exports = 0
        val result = SubstancesWidgetTapRunner(repository) { exports++ }.run(id)
        assertEquals(SubstancesWidgetTapResult.Failed, result)
        assertTrue(db.dao().intakePage(id, 1, 0).isEmpty())
        assertEquals(10.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(0, exports)
    }

    @Test fun missingHistoryRollsBackTheDoseStockAndPrescriptionBeforeFeedback() = database { db, repository ->
        val id = save(repository, "T")
        val prescription = db.dao().insertPrescription(PrescriptionEntity(
            substanceId = id, prescriptionEpochDay = LocalDate.now().toEpochDay(),
            quantityPrescribed = 3.0, refillEveryMonths = 1, remainingDoses = 3, doseMg = 2.0,
        ))
        var exports = 0
        val runner = SubstancesWidgetTapRunner(repository) { exports++ }
        val first = runner.run(id) as SubstancesWidgetTapResult.Recorded
        val adjustments = db.dao().observeStockAdjustments().first()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TEMP TRIGGER ignore_history BEFORE INSERT ON mutation_events " +
            "WHEN NEW.event_type = 'substances.intake.created' BEGIN SELECT RAISE(IGNORE); END")
        // An older T entry must never serve as confirmation for a later tap.
        assertEquals(SubstancesWidgetTapResult.Failed, runner.run(id))
        assertEquals(first.intakeId, db.dao().intakePage(id, 2, 0).single().id)
        assertEquals(adjustments, db.dao().observeStockAdjustments().first())
        assertEquals(8.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(2, db.dao().prescriptionById(prescription)!!.remainingDoses)
        assertEquals(1, exports)
    }

    @Test fun nestedWidgetTapCannotPromiseAnUncommittedIntake() = database { db, repository ->
        val id = save(repository, "T")
        var exports = 0
        db.withTransaction {
            assertEquals(SubstancesWidgetTapResult.Failed, SubstancesWidgetTapRunner(repository) { exports++ }.run(id))
        }
        assertTrue(db.dao().intakePage(id, 1, 0).isEmpty())
        assertEquals(10.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
        assertEquals(0, exports)
    }

    @Test fun widgetIntakeRemainsVisibleBeyondFiveHundredUnrelatedIntakes() = database { db, repository ->
        val id = save(repository, "T")
        val other = save(repository, "Other")
        val runner = SubstancesWidgetTapRunner(repository) {}
        val first = runner.run(id) as SubstancesWidgetTapResult.Recorded
        val now = System.currentTimeMillis()
        db.dao().insertIntakes(List(501) { index ->
            val at = now + 86_400_000 + index
            IntakeEventEntity(substanceId = other, timestampMs = at, timestampUtc = at, dose = 1.0, doseUnit = "mg")
        })
        assertTrue(db.dao().observeRecentIntakes().first().none { it.substanceId == id })
        val pages = withTimeout(15_000) {
            repository.observeIntakes(id, 2).onEach { rows ->
                if (rows.size == 1) assertTrue(runner.run(id) is SubstancesWidgetTapResult.Recorded)
            }.take(2).toList()
        }
        assertEquals(first.intakeId, pages.first().single().id)
        assertEquals(listOf(id, id), pages.last().map { it.substanceId })
        assertEquals(first.intakeId, pages.last().last().id)
        assertEquals(pages.last().first(), repository.observeIntakes(id, 1).first().single())
    }

    @Test fun backupSchedulingFailureStillReportsTheCommittedIntake() = database { db, repository ->
        val id = save(repository, "Widget Intake")

        val result = SubstancesWidgetTapRunner(repository) { error("Scheduler unavailable") }.run(id)

        assertTrue(result is SubstancesWidgetTapResult.Recorded)
        assertEquals((result as SubstancesWidgetTapResult.Recorded).intakeId, db.dao().recentIntakes().single().id)
        assertEquals(8.0, db.dao().substanceById(id)!!.stockCurrent, 0.0)
    }

    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) yieldAll(views(root.getChildAt(index)))
        }
    }

    private fun awaitUi(message: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!ready()) Thread.sleep(10)
        }
        assertTrue(message, ready())
    }

    private fun canonicalDatabase(block: (PersonalHubDatabase, SostanzeRepository) -> Unit) {
        PersonalHubDatabase.resetForTests()
        val db = PersonalHubDatabase.get(context)
        try {
            db.openHelper.writableDatabase
            DatabaseStartupGate.onApplicationStartupChecked(context, true)
            block(db, SostanzeRepository(db))
        } finally {
            DatabaseStartupGate.onApplicationStartupChecked(context, false)
            PersonalHubDatabase.resetForTests()
            context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
        }
    }

    private fun database(block: suspend (PersonalHubDatabase, SostanzeRepository) -> Unit) = runBlocking {
        val name = "substances-widget-${UUID.randomUUID()}.db"
        val db = PersonalHubDatabase.openTemporary(context, name)
        try { block(db, SostanzeRepository(db)) } finally { db.close(); context.deleteDatabase(name) }
    }

    private suspend fun save(
        repository: SostanzeRepository,
        name: String,
        stock: Double = 10.0
    ): Long =
        (repository.saveSubstance(substance(name, stock)) as SubstanceSaveOutcome.Saved).id

    private fun substance(name: String, stock: Double) = SubstanceEntity(
        name = name,
        type = SubstanceTypes.FARMACO,
        stockCurrent = stock,
        stockUnit = "mg",
        dosePerIntake = 2.0,
        doseUnit = "mg",
        dailyFrequency = 10,
        startEpochDay = LocalDate.now().minusDays(1).toEpochDay(),
        forever = true,
        prn = true,
    )
}
