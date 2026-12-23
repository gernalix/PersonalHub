package com.gernalix.sostanze

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.hub.SubstanceHubAdapter
import com.gernalix.personalhub.core.ui.R as HubUi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    qualifiers = "w480dp-h900dp",
    instrumentedPackages = ["com.gernalix.personalhub.core.database.capsules.identity"],
)
class SubstanceSinceWhenNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After fun resetDatabase() {
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = false)
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun savingWithOptInAndUsingTheCardMenuShareTheRecordedCreationTime() {
        resetDatabase()
        val db = PersonalHubDatabase.get(context)
        db.openHelper.writableDatabase
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { activity ->
            compose.onNodeWithText("+").performClick()
            val name = "Counter fixture"
            compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.name)))
                .performTextInput(name)
            compose.onNodeWithText(context.getString(HubUi.string.since_when_create_counter))
                .performScrollTo().performClick()
            compose.onNodeWithText(context.getString(R.string.save)).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("substance-editor").fetchSemanticsNodes().isEmpty()
            }

            val substance = runBlocking { db.dao().allSubstances().single() }
            val creationTime = db.openHelper.readableDatabase.query(
                "SELECT occurred_at FROM hub_activity_log WHERE action = 'substance_created' AND entity_id = ?",
                arrayOf(substance.id.toString()),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(0)
            }
            val shadow = shadowOf(activity.get())
            val automatic = awaitSinceWhenLaunch(activity.get())
            assertEquals(HubDeepLinkContract.ACTION_CREATE_SINCE_WHEN_INTERNAL, automatic.action)
            val autoTarget = creationTarget(automatic)
            assertTrue(autoTarget.startEnabled)
            assertEquals("substances/substance", autoTarget.source.entityType)
            assertEquals(substance.canonicalId, autoTarget.source.entityId)
            assertEquals(name, autoTarget.source.defaultCounterTitle)
            assertEquals("added_at", autoTarget.source.timestampSources.single().id)
            assertEquals(creationTime, autoTarget.source.timestampSources.single().timestamp)

            val card = "substance-dose-${substance.id}"
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(card).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("...").performClick()
            val menuLabel = context.getString(R.string.since_when_create_counter)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(menuLabel).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(menuLabel).performClick()

            val review = requireNotNull(shadow.nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, review.action)
            val reviewTarget = creationTarget(review)
            assertFalse(reviewTarget.startEnabled)
            assertEquals(autoTarget.source, reviewTarget.source)
        }
    }

    @Test fun rejectedTagWriteRollsBackTheSubstanceAndKeepsTheFormForRetry() {
        resetDatabase()
        val db = PersonalHubDatabase.get(context)
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER reject_fixture_tag BEFORE INSERT ON hub_tags
            WHEN NEW.name = 'Fixture rejected tag'
            BEGIN SELECT RAISE(ABORT, 'Fixture tag rejected'); END
            """.trimIndent(),
        )
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)

        Robolectric.buildActivity(MainActivity::class.java).setup().use { activity ->
            compose.onNodeWithText("+").performClick()
            val name = "Retry fixture substance"
            val tag = "Fixture rejected tag"
            compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.name))).performTextInput(name)
            compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.context_tags)))
                .performScrollTo().performTextInput(tag)
            compose.onNodeWithText(context.getString(HubUi.string.since_when_create_counter))
                .performScrollTo().performClick()
            val saveLabel = context.getString(R.string.save)
            compose.onNodeWithText(saveLabel).performClick()
            val error = context.getString(R.string.substance_save_failed)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText(saveLabel) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction() and hasText(name)).assertExists()
            compose.onNode(hasSetTextAction() and hasText(tag)).assertExists()
            assertTrue(runBlocking { db.dao().allSubstances().isEmpty() })
            val shadow = shadowOf(activity.get())
            assertEquals(null, shadow.peekNextStartedActivity())

            sqlite.execSQL("DROP TRIGGER reject_fixture_tag")
            compose.onNodeWithText(saveLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("substance-editor").fetchSemanticsNodes().isEmpty()
            }
            val substance = runBlocking { db.dao().allSubstances().single() }
            assertEquals(name, substance.name)
            assertEquals(listOf(tag), runBlocking { SostanzeRepository(db).tagsForSubstance(substance.id).map { it.name } })
            val launch = awaitSinceWhenLaunch(activity.get())
            assertEquals(substance.canonicalId, creationTarget(launch).source.entityId)
        }
    }

    private fun awaitSinceWhenLaunch(activity: MainActivity): Intent {
        val shadow = shadowOf(activity)
        compose.waitUntil(5_000) { compose.runOnIdle { shadow.peekNextStartedActivity() != null } }
        return requireNotNull(shadow.nextStartedActivity)
    }

    @Test fun editingTheNameKeepsRecentConsumptionAndAnExplicitStockChangeIsRecorded() {
        resetDatabase()
        val db = PersonalHubDatabase.get(context)
        val repository = SostanzeRepository(db)
        val original = runBlocking {
            val saved = repository.saveSubstance(SubstanceEntity(
                name = "Stock fixture",
                type = "farmaco",
                stockCurrent = 10.0,
                stockUnit = "ml",
                dosePerIntake = 2.12345,
                doseUnit = "ml",
                dailyFrequency = 0,
                startEpochDay = 20_000,
                prn = true,
            )) as SubstanceSaveOutcome.Saved
            requireNotNull(repository.substanceById(saved.id))
        }
        HubContextRuntime.initialize(context, listOf(SubstanceHubAdapter(context)))
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)
        val uri = HubDeepLinkContract.moduleUri("substances", "substanceId" to original.canonicalId)
        val edit = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_EDIT).setData(uri)
        val afterIntake = original.stockCurrent - original.dosePerIntake

        Robolectric.buildActivity(MainActivity::class.java, edit).setup().use { activity ->
            val editor = "substance-editor"
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(editor).fetchSemanticsNodes().isNotEmpty() }
            val intake = runBlocking { repository.recordIntake(original.id) }
            assertTrue(intake is IntakeOutcome.Recorded)
            assertEquals(afterIntake, runBlocking { requireNotNull(repository.substanceById(original.id)).stockCurrent }, 0.0)

            val renamed = "Renamed stock fixture"
            compose.onNode(hasSetTextAction() and hasText(original.name)).performTextReplacement(renamed)
            val saveLabel = context.getString(R.string.save)
            compose.onNodeWithText(saveLabel).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(editor).fetchSemanticsNodes().isEmpty() }
            val saved = runBlocking { requireNotNull(repository.substanceById(original.id)) }
            assertEquals(renamed, saved.name)
            assertEquals(afterIntake, saved.stockCurrent, 0.0)
            assertEquals(original.dosePerIntake, saved.dosePerIntake, 0.0)
            assertEquals(original.stockUnit, saved.stockUnit)
            assertEquals(original.doseUnit, saved.doseUnit)
            assertEquals(1, runBlocking { db.dao().observeStockAdjustments().first().size })

            val reopen = Intent(edit).setData(uri.buildUpon().appendQueryParameter("history_request", "stock").build())
            compose.runOnIdle { activity.newIntent(reopen) }
            val stockField = hasSetTextAction() and hasText(context.getString(R.string.stock_amount, original.stockUnit))
            compose.waitUntil(5_000) { compose.onAllNodes(stockField).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(stockField).performTextReplacement("12")
            compose.onNodeWithText(saveLabel).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(editor).fetchSemanticsNodes().isEmpty() }

            assertEquals(12.0, runBlocking { requireNotNull(repository.substanceById(original.id)).stockCurrent }, 0.0)
            val ledger = runBlocking { db.dao().observeStockAdjustments().first() }
            assertEquals(setOf((afterIntake - original.stockCurrent) to afterIntake, (12.0 - afterIntake) to 12.0),
                ledger.map { it.delta to it.resultingStock }.toSet())
        }
    }

    @Test fun manualStockKeepsTheDraftAfterRejectionAndCommitsOnlyTheSuccessfulRetry() {
        resetDatabase()
        val db = PersonalHubDatabase.get(context)
        val repository = SostanzeRepository(db)
        val original = runBlocking {
            val saved = repository.saveSubstance(SubstanceEntity(
                name = "Manual stock fixture", type = "farmaco", stockCurrent = 10.0, stockUnit = "mg",
                dosePerIntake = 2.0, doseUnit = "mg", dailyFrequency = 1, startEpochDay = 20_000,
            )) as SubstanceSaveOutcome.Saved
            requireNotNull(repository.substanceById(saved.id))
        }
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("""
            CREATE TRIGGER reject_fixture_manual_stock BEFORE INSERT ON stock_adjustments
            BEGIN SELECT RAISE(ABORT, 'Fixture stock movement rejected'); END
        """.trimIndent())

        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            compose.onNodeWithText(context.getString(R.string.tab_stock))
                .performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(original.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(original.name).performSemanticsAction(SemanticsActions.OnClick) { it() }

            val save = compose.onNodeWithText(context.getString(R.string.save))
            val amount = compose.onNodeWithTag("stock-adjust-amount")
            val note = compose.onNode(hasSetTextAction() and hasText(context.getString(R.string.optional_note)))
            amount.performTextReplacement("24")
            note.performTextReplacement("Fixture correction")
            save.performSemanticsAction(SemanticsActions.OnClick) { it() }
            val insufficient = context.getString(R.string.stock_adjust_insufficient, "10", "mg")
            compose.waitUntil(5_000) { compose.onAllNodesWithText(insufficient).fetchSemanticsNodes().isNotEmpty() }
            amount.assertTextContains("24")

            amount.performTextReplacement("3")
            save.performSemanticsAction(SemanticsActions.OnClick) { it() }
            val failed = context.getString(R.string.stock_adjust_failed)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty() }
            amount.assertTextContains("3")
            note.assertTextContains("Fixture correction")
            runBlocking {
                assertEquals(original, repository.substanceById(original.id))
                assertTrue(db.dao().observeStockAdjustments().first().isEmpty())
            }

            sqlite.execSQL("DROP TRIGGER reject_fixture_manual_stock")
            save.performSemanticsAction(SemanticsActions.OnClick) { it() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("stock-adjust-editor").fetchSemanticsNodes().isEmpty() }
            runBlocking {
                assertEquals(7.0, requireNotNull(repository.substanceById(original.id)).stockCurrent, 0.0)
                val movement = db.dao().observeStockAdjustments().first().single()
                assertEquals(-3.0, movement.delta, 0.0)
                assertEquals(7.0, movement.resultingStock, 0.0)
                assertEquals("Fixture correction", movement.note)
            }
        }
    }

    private fun creationTarget(intent: Intent): HubDeepLinkContract.SinceWhenCreateTarget =
        HubDeepLinkContract.parse(intent.data).target as HubDeepLinkContract.SinceWhenCreateTarget
}
