package com.gernalix.personalhub

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.supercontacts.app.hub.PeopleHubAdapter
import com.gernalix.sostanze.data.IntakeEventEntity
import com.gernalix.sostanze.data.SubstanceEntity
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Real journal-to-owned-editor navigation; appended synthetic data in an emulator QA package only. */
class HistoryEntryEditorDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val database get() = PersonalHubDatabase.get(context)

    @Before fun requireIsolatedEmulator() {
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    @After fun finishOnlyQaActivities() {
        instrumentation.runOnMainSync {
            Stage.values().filter { it != Stage.DESTROYED }.flatMap {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).toList()
            }.distinct().filter { it.packageName == context.packageName }.forEach { it.finish() }
        }
    }

    @Test fun peopleHistoryOpensTheContactFormAndTheSameEntryCanBeOpenedAgain() {
        val adapter = PeopleHubAdapter(context)
        assertFalse(runBlocking { adapter.exists("missing-" + UUID.randomUUID()) })
        val person = runBlocking { requireNotNull(adapter.create(HubCreateRequest("Editperson" + System.nanoTime()))) }
        openTwice(person, "contact-form", context.getString(com.supercontacts.app.R.string.cancel))
    }

    @Test fun peopleFirstNameAndSurnameOpenDistinctGroupsBeyondTheCurrentSearch() {
        val suffix = System.nanoTime().toString().takeLast(5)
        val first = "Alex$suffix"
        val last = "De Luca$suffix"
        val label = "$first $last"
        val byFirst = "$first Jones"
        val byLast = "Nora $last"
        val wrongRole = "Mia $first"
        runBlocking {
            val dao = database.contactsDao()
            val now = System.currentTimeMillis()
            val id = dao.insertContact(com.supercontacts.app.data.local.ContactEntity(createdAt = now, updatedAt = now))
            dao.insertField(com.supercontacts.app.data.local.ContactFieldEntity(contactId = id,
                fieldType = "name", value = label, addedAt = now, isPrimary = true))
            val adapter = PeopleHubAdapter(context)
            for (name in listOf(byFirst, byLast, wrongRole)) requireNotNull(adapter.create(HubCreateRequest(name)))
        }
        fun waitFor(matcher: SemanticsMatcher) {
            compose.waitUntil(15_000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        }
        fun fromTitle(tag: String, text: String) = hasAnyAncestor(hasTestTag(tag)) and hasText(text) and hasClickAction()
        fun group(tag: String, part: String, caption: String, other: String, excluded: String) {
            val matcher = fromTitle(tag, part)
            waitFor(matcher)
            compose.onNode(matcher, useUnmergedTree = true).assertIsDisplayed().performClick()
            val dialog = hasAnyAncestor(isDialog())
            waitFor(dialog and hasText("People · 2"))
            for (expected in listOf(caption, label, other)) {
                compose.onNode(dialog and hasText(expected), useUnmergedTree = true).assertIsDisplayed()
            }
            for (absent in listOf(excluded, wrongRole)) {
                compose.onAllNodes(dialog and hasText(absent), useUnmergedTree = true).assertCountEquals(0)
            }
            compose.onNode(dialog and hasText("Close"), useUnmergedTree = true).performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        }
        context.startActivity(Intent().setClassName(context.packageName, "com.supercontacts.app.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        run {
            val device = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
            val deny = androidx.test.uiautomator.By.res(java.util.regex.Pattern.compile(
                ".*:id/permission_deny(?:_and_dont_ask_again)?_button"))
                .pkg(java.util.regex.Pattern.compile("com\\.(google\\.android|android)\\.permissioncontroller"))
            compose.waitUntil(25_000) {
                device.findObject(deny)?.click()
                device.currentPackageName == context.packageName &&
                    compose.onAllNodesWithTag("module-content-tab").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithTag("module-content-tab").performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            val cancel = hasText(context.getString(com.supercontacts.app.R.string.cancel)) and hasAnyAncestor(isDialog())
            if (compose.onAllNodes(cancel).fetchSemanticsNodes().isNotEmpty()) compose.onNode(cancel).performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement(label)
            val row = "contact-row-$label"
            await(row)
            group(row, first, "First name", byFirst, byLast)
            group(row, last, "Last name", byLast, byFirst)
            // The centre of the card can be a name link. Open the person via the avatar.
            compose.onNode(hasTestTag("contact-row-avatar") and hasAnyAncestor(hasTestTag(row)),
                useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }
            await("contact-detail-name")
            group("contact-detail-name", first, "First name", byFirst, byLast)
            group("contact-detail-name", last, "Last name", byLast, byFirst)
            compose.onNodeWithTag("detail-action-edit").performClick()
            await("contact-form")
            compose.onNodeWithTag("contact-field-first-name").assertTextContains(first)
            compose.onNodeWithTag("contact-field-last-name").assertTextContains(last)
        }
    }

    @Test fun placesHistoryOpensThePlaceEditorAndTheSameEntryCanBeOpenedAgain() {
        val place = runBlocking { requireNotNull(PlacesHubAdapter(context).create(HubCreateRequest("Editplace" + System.nanoTime()))) }
        openTwice(place, "place-editor", context.getString(com.gernalix.luoghi.R.string.cancel))
    }

    @Test fun intakeHistoryEditsTheTotalDoseAndPreservesUnchangedTimestampPrecision() {
        val suffix = System.nanoTime().toString()
        val at = System.currentTimeMillis() / 60_000 * 60_000 - 120_000 + 45_678
        val (substanceId, intakeId) = runBlocking {
            val dao = database.dao()
            val substance = dao.insertSubstance(SubstanceEntity(name = "Editintake$suffix", canonicalName = "editintake$suffix",
                type = "integratore", stockCurrent = 15.0, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = 20_000))
            val intake = dao.insertIntake(IntakeEventEntity(substanceId = substance, timestampMs = at, timestampUtc = at,
                dose = 2.0, doseUnit = "mg", quantity = 2.5, appliedStockDelta = -5.0))
            substance to intake
        }
        val originalIntake = runBlocking { requireNotNull(database.dao().intakeById(intakeId)) }
        val ref = HubEntityRef("substances", "intake", CanonicalIdentityCapsule(context).canonicalId("intake_events", intakeId))
        val (event, transaction) = eventFor(ref)
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            val row = "history-row-semantic:$transaction:substances"
            await(row)
            tapEntryBody(row)
            await("intake-editor")
            compose.onNodeWithTag("intake-editor-dose").assertTextContains("5")
            val dateField = compose.onNodeWithTag("intake-editor-time").fetchSemanticsNode().config[
                androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            assertFalse("Raw epoch must not be exposed", dateField.contains(at.toString()))
            assertTrue(dateField.contains("-"))
            compose.onNodeWithTag("intake-editor-dose").performTextReplacement("40")
            compose.onNodeWithTag("intake-editor-dose").assertTextContains("40")
            val save = context.getString(com.gernalix.sostanze.R.string.save)
            compose.onNodeWithText(save).assertIsEnabled()
            awaitStableButton(save)
            compose.onNodeWithText(save).performClick()
            try {
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("intake-editor").fetchSemanticsNodes().isEmpty() }
            } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                runBlocking {
                    val value = requireNotNull(database.dao().intakeById(intakeId))
                    println("INTAKE_DIAGNOSTIC dose_updated=${value.quantity * value.dose == 40.0} stock_zero=${database.dao().substanceById(substanceId)?.stockCurrent == 0.0}")
                }
                for ((name, resource) in listOf("missing" to com.gernalix.sostanze.R.string.intake_edit_missing,
                    "units" to com.gernalix.sostanze.R.string.intake_edit_units, "invalid" to com.gernalix.sostanze.R.string.intake_edit_invalid)) {
                    println("INTAKE_DIAGNOSTIC error_$name=" + compose.onAllNodesWithText(context.getString(resource)).fetchSemanticsNodes().isNotEmpty())
                }
                throw error
            }
            runBlocking {
                val intake = requireNotNull(database.dao().intakeById(intakeId))
                assertEquals(at, intake.timestampUtc); assertEquals(at, intake.timestampMs)
                assertEquals(2.5, intake.quantity, 0.0)
                assertEquals(40.0, intake.quantity * intake.dose, 0.0)
                assertEquals(-20.0, intake.appliedStockDelta, 0.0)
                assertEquals(0.0, requireNotNull(database.dao().substanceById(substanceId)).stockCurrent, 0.0)
            }
            await("hub-feedback-undo")
            compose.onNodeWithTag("hub-feedback-undo").performClick()
            compose.waitUntil(10_000) { runBlocking { database.dao().intakeById(intakeId) == originalIntake } }
            assertEquals(15.0, runBlocking { requireNotNull(database.dao().substanceById(substanceId)).stockCurrent }, 0.0)
        }
    }

    @Test fun customDoseRecordsEnteredMilligramsOnceAndPreservesDefault() {
        val name = "Custommg${System.nanoTime()}"
        val id = runBlocking {
            database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                type = "integratore", stockCurrent = 100.0, stockUnit = "mg", dosePerIntake = 10.0,
                doseUnit = "mg", dailyFrequency = 0, startEpochDay = java.time.LocalDate.now().minusDays(1).toEpochDay(),
                forever = true, prn = true))
        }
        fun entries() = runBlocking { database.dao().recentIntakes().filter { it.substanceId == id } }
        fun openDose() {
            await("choose-dose-$id")
            compose.onNodeWithTag("choose-dose-$id").performScrollTo().performClick()
            await("intake-new-dose")
            compose.onNodeWithTag("intake-new-dose").assertTextContains("Dose (mg)").assertTextContains("10")
        }
        ActivityScenario.launch<android.app.Activity>(Intent().setClassName(context.packageName,
            "com.gernalix.sostanze.MainActivity").setData(HubDeepLinkContract.moduleUri("substances"))).use {
            compose.waitUntil(15_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextReplacement(name)
            openDose()
            compose.onNodeWithTag("intake-new-dose").performTextReplacement("20")
            compose.onNodeWithText(context.getString(com.gernalix.sostanze.R.string.cancel)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("intake-new-dose").fetchSemanticsNodes().isEmpty() }
            assertTrue(entries().isEmpty())
            openDose()
            for (invalid in listOf("", "0")) {
                compose.onNodeWithTag("intake-new-dose").performTextReplacement(invalid)
                compose.onNodeWithTag("intake-record").assertIsNotEnabled()
            }
            compose.onNodeWithTag("intake-new-dose").performTextReplacement("25,125")
            compose.onNodeWithTag("intake-record").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { entries().size == 1 && compose.onAllNodesWithTag("intake-new-dose").fetchSemanticsNodes().isEmpty() }
            val saved = entries().single()
            assertEquals(25.125, saved.dose, 0.0)
            assertEquals("mg", saved.doseUnit)
            assertEquals(1.0, saved.quantity, 0.0)
            assertEquals(-25.125, saved.appliedStockDelta, 0.0)
            val substance = runBlocking { requireNotNull(database.dao().substanceById(id)) }
            assertEquals(74.875, substance.stockCurrent, 0.0)
            assertEquals(10.0, substance.dosePerIntake, 0.0)
            compose.onNodeWithTag("substance-dose-$id").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { entries().size == 2 }
            assertEquals(10.0, entries().single { it.id != saved.id }.dose, 0.0)
            assertEquals(64.875, runBlocking { requireNotNull(database.dao().substanceById(id)).stockCurrent }, 0.0)
        }
    }

    @Test fun actualDoseButtonsRecordAtZeroAndInsufficientStockWithoutNegativeInventory() {
        val suffix = System.nanoTime().toString()
        val fixtures = runBlocking {
            listOf(0.0, 0.5).mapIndexed { index, stock ->
                val name = "Zerostock$index$suffix"
                val id = database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                    type = "integratore", stockCurrent = stock, stockUnit = "mg", dosePerIntake = 2.0,
                    doseUnit = "mg", dailyFrequency = 1, startEpochDay = java.time.LocalDate.now().minusDays(1).toEpochDay(),
                    forever = true, prn = true))
                Triple(id, name, stock)
            }
        }
        ActivityScenario.launch<android.app.Activity>(Intent().setClassName(context.packageName,
            "com.gernalix.sostanze.MainActivity").setData(HubDeepLinkContract.moduleUri("substances"))).use {
            for ((id, name, stock) in fixtures) {
                compose.waitUntil(15_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasSetTextAction()).performTextReplacement(name)
                await("substance-dose-$id")
                compose.onNodeWithTag("substance-dose-$id").assertIsEnabled().performClick()
                compose.waitUntil(10_000) {
                    database.openHelper.readableDatabase.query("SELECT count(*) FROM intake_events WHERE substance_id=?",
                        arrayOf(id)).use { c -> check(c.moveToFirst()); c.getInt(0) == 1 }
                }
                runBlocking {
                    assertEquals(0.0, requireNotNull(database.dao().substanceById(id)).stockCurrent, 0.0)
                    val intake = database.dao().recentIntakes().single { it.substanceId == id }
                    assertEquals(2.0, intake.dose, 0.0); assertEquals(1.0, intake.quantity, 0.0)
                    assertEquals(-stock, intake.appliedStockDelta, 0.0)
                }
            }
        }
    }

    @Test fun prescriptionHistoryAndRecordsOpenExactOwnedFormAndCanBeOpenedAgain() {
        val name = "Prescriptioneditor" + System.nanoTime()
        val day = java.time.LocalDate.now().toEpochDay()
        val id = runBlocking {
            val substance = database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                type = "farmaco", stockCurrent = 20.0, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = day, forever = true))
            database.dao().insertPrescription(com.gernalix.sostanze.data.PrescriptionEntity(
                substanceId = substance, prescriptionEpochDay = day, quantityPrescribed = 30.0,
                refillEveryMonths = 1, orderEpochDay = day, packageDoseCount = 30, remainingDoses = 17, doseMg = 2.0))
        }
        val before = runBlocking { requireNotNull(database.dao().prescriptionById(id)) }
        val canonical = CanonicalIdentityCapsule(context).canonicalId("prescriptions", id)
        val (event, transaction) = eventFor(HubEntityRef("substances", "prescription", canonical))
        val row = "history-row-semantic:$transaction:substances"
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java).setData(HubDeepLinkContract.eventUri(event))).use {
            await(row)
            tapEntryBody(row)
            await("prescription-editor")
            compose.onNodeWithTag("prescription-editor").assertIsDisplayed()
            val inEditor = hasAnyAncestor(hasTestTag("prescription-editor"))
            compose.onNode(hasText(name) and !hasSetTextAction() and inEditor).assertExists()
            compose.onNode(hasSetTextAction() and hasText("17") and inEditor).assertExists()
            compose.onNodeWithText(context.getString(com.gernalix.sostanze.R.string.cancel)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("prescription-editor").fetchSemanticsNodes().isEmpty() }
            assertEquals(before, runBlocking { database.dao().prescriptionById(id) })
            await("module-history-tab")
            compose.onNodeWithTag("module-history-tab").performClick()
            await("history-query")
            compose.onNodeWithTag("history-query").performTextReplacement(name)
            await(row)
            tapEntryBody(row)
            await("prescription-editor")
            compose.onNode(hasSetTextAction() and hasText("17") and inEditor).assertExists()
            compose.onNodeWithText(context.getString(com.gernalix.sostanze.R.string.cancel)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("prescription-editor").fetchSemanticsNodes().isEmpty() }
            assertEquals(before, runBlocking { database.dao().prescriptionById(id) })
            compose.onNodeWithTag("module-history-tab").performClick()
            await("history-mode-records")
            compose.onNodeWithTag("history-mode-records").performClick()
            val record = "history-row-record:$canonical"
            await(record)
            tapEntryBody(record)
            await("prescription-editor")
            compose.onNode(hasSetTextAction() and hasText("17") and inEditor).assertExists()
            compose.onNodeWithText(context.getString(com.gernalix.sostanze.R.string.cancel)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("prescription-editor").fetchSemanticsNodes().isEmpty() }
            assertEquals(before, runBlocking { database.dao().prescriptionById(id) })
        }
    }

    @Test fun prescriptionLinksArePreservedReplacedAndExplicitlyRemovedThroughHumanChoices() {
        val suffix = System.nanoTime().toString()
        val people = PeopleHubAdapter(context)
        val person = runBlocking { requireNotNull(people.create(HubCreateRequest("Doctor" + suffix))) }
        val doctorId = requireNotNull(CanonicalIdentityCapsule(context).localKey("people/person", person.ref.canonicalId)).toLong()
        val name = "Linkprescription" + suffix
        val (id, costId) = runBlocking {
            val finance = database.financeDao()
            val account = com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount(name = name, currency = "EUR")
            finance.add(account)
            val title = finance.add(com.gernalix.personalhub.core.database.capsules.soldi.FinanceTitle(name = name))
            val now = System.currentTimeMillis()
            val cost = finance.add(com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction(
                accountId = account.id, titleId = title, amount = "-12.34", currency = "EUR",
                chainId = null, placeId = null, notes = "Synthetic editor QA", occurredAt = now, createdAt = now, updatedAt = now))
            val day = java.time.LocalDate.now().toEpochDay()
            val substance = database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                type = "farmaco", stockCurrent = 20.0, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = day, forever = true))
            database.dao().insertPrescription(com.gernalix.sostanze.data.PrescriptionEntity(
                substanceId = substance, prescriptionEpochDay = day, quantityPrescribed = 30.0,
                refillEveryMonths = 1, orderEpochDay = day, packageDoseCount = 30, remainingDoses = 17, doseMg = 2.0,
                prescriptionDateUtc = java.time.LocalDate.ofEpochDay(day).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toString(),
                doctorContactId = doctorId, financeTransactionId = cost)) to cost
        }
        val canonical = CanonicalIdentityCapsule(context).canonicalId("prescriptions", id)
        val inEditor = hasAnyAncestor(hasTestTag("prescription-editor"))
        fun edit(block: () -> Unit) {
            val uri = HubDeepLinkContract.entityUri(HubEntityRef("substances", "prescription", canonical), HubDeepLinkContract.ACTION_EDIT)
                .buildUpon().appendQueryParameter("history_request", UUID.randomUUID().toString()).build()
            ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java).setData(uri)).use {
                await("prescription-editor")
                assertTrue(compose.onAllNodesWithText("People contact ID").fetchSemanticsNodes().isEmpty())
                assertTrue(compose.onAllNodesWithText("Soldi transaction ID").fetchSemanticsNodes().isEmpty())
                block()
                val save = context.getString(com.gernalix.sostanze.R.string.save)
                awaitStableButton(save)
                compose.onNodeWithText(save).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("prescription-editor").fetchSemanticsNodes().isEmpty() }
            }
        }
        val original = runBlocking { requireNotNull(database.dao().prescriptionById(id)) }
        edit {
            compose.onNodeWithTag("prescription-doctor-search").performScrollTo().performTextReplacement("NoMatch" + suffix)
            compose.onNodeWithTag("prescription-cost-search").performScrollTo().performTextReplacement("NoMatch" + suffix)
        }
        assertEquals(original, runBlocking { database.dao().prescriptionById(id) })
        edit {
            compose.onNodeWithTag("prescription-remove-doctor").performScrollTo().performClick()
            compose.onNodeWithTag("prescription-remove-cost").performScrollTo().performClick()
        }
        assertEquals(original.copy(doctorContactId = null, financeTransactionId = null, doctorCanonicalId = null, transactionCanonicalId = null), runBlocking { database.dao().prescriptionById(id) })
        edit {
            compose.onNodeWithTag("prescription-doctor-search").performScrollTo().performTextReplacement("Doctor" + suffix)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Doctor" + suffix) and hasClickAction() and !hasSetTextAction() and inEditor).fetchSemanticsNodes().isNotEmpty() }
            val doctorChoice = hasText("Doctor" + suffix) and hasClickAction() and !hasSetTextAction() and inEditor
            compose.onNode(doctorChoice).performScrollTo()
            awaitStableNode(doctorChoice)
            compose.onNode(doctorChoice).performClick().assertIsSelected()
            compose.onNodeWithTag("prescription-cost-search").performScrollTo()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(name) and hasClickAction() and !hasSetTextAction() and inEditor).fetchSemanticsNodes().isNotEmpty() }
            val costChoice = hasText(name) and hasClickAction() and !hasSetTextAction() and inEditor
            compose.onNode(costChoice).performScrollTo()
            awaitStableNode(costChoice)
            compose.onNode(costChoice).performClick().assertIsSelected()
        }
        val result = runBlocking { requireNotNull(database.dao().prescriptionById(id)) }
        assertEquals(doctorId, result.doctorContactId)
        assertEquals(costId, result.financeTransactionId)
        assertEquals(original, result)
    }

    private fun openTwice(summary: HubEntitySummary, tag: String, cancel: String) {
        val (event, transaction) = eventFor(summary.ref)
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use { original ->
            val row = "history-row-semantic:$transaction:${summary.ref.moduleId}"
            await(row)
            tapEntryBody(row)
            await(tag)
            compose.onNodeWithTag(tag).assertIsDisplayed()
            compose.onNode(hasSetTextAction() and hasText(summary.label)).assertExists()
            // Remove the background fixture Activity before checking the owning module's History.
            // This does not alter the owner Activity, profile, data or retained History ViewModel.
            original.onActivity { it.finish() }
            compose.onNodeWithText(cancel).performClick()
            await("module-history-tab"); compose.onNodeWithTag("module-history-tab").performClick()
            await("history-query"); compose.onNodeWithTag("history-query").performTextReplacement(summary.label)
            await(row)
            tapEntryBody(row)
            await(tag)
            compose.onNodeWithTag(tag).assertIsDisplayed()
            compose.onNode(hasSetTextAction() and hasText(summary.label)).assertExists()
        }
    }

    @Test fun moneyHistoryOpensOriginalTransactionEditorRepeatedlyWithoutChangingLedger() {
        val title = "Historymoney" + System.nanoTime()
        val transaction = runBlocking {
            val dao = database.financeDao()
            val account = com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount(name = title, currency = "EUR")
            dao.add(account)
            val titleId = dao.add(com.gernalix.personalhub.core.database.capsules.soldi.FinanceTitle(name = title))
            val now = System.currentTimeMillis()
            val id = dao.add(com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction(
                accountId = account.id, titleId = titleId, amount = "-42.35", currency = "EUR", chainId = null,
                placeId = null, notes = "Synthetic History fixture", occurredAt = now, createdAt = now, updatedAt = now))
            requireNotNull(dao.transaction(id))
        }
        openHistoryEditorTwice(HubEntityRef("soldi", "transaction", transaction.uuid), "soldi", title,
            "soldi-transaction-editor") {
            compose.onNodeWithText("‹").performClick()
        }
        assertEquals(transaction, runBlocking { database.financeDao().transaction(transaction.id) })
    }

    @Test fun timerHistoryOpensCompletedSessionEditorRepeatedlyWithoutChangingSession() {
        val title = "Historytimer" + System.nanoTime()
        val now = System.currentTimeMillis()
        val sql = database.openHelper.writableDatabase
        // Synthetic completed row only: this fixture does not create running timers, alarms or snapshot state.
        val values = android.content.ContentValues().apply {
            put("title", title); put("start_ms", now - 120_000); put("end_ms", now - 60_000)
            put("created_at_ms", now); put("updated_at_ms", now)
        }
        val id = sql.insert("sessions", android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT, values)
        check(id > 0)
        val canonical = CanonicalIdentityCapsule(context).canonicalId("sessions", id)
        openHistoryEditorTwice(HubEntityRef("timer", "session", canonical), "timer", title,
            "timer-session-editor") {
            compose.onNodeWithContentDescription(context.getString(com.example.multitimetracker.R.string.annulla)).performClick()
        }
        sql.query("SELECT title,start_ms,end_ms,deleted_at_ms FROM sessions WHERE id=?", arrayOf(id)).use {
            assertTrue(it.moveToFirst()); assertEquals(title, it.getString(0))
            assertEquals(now - 120_000, it.getLong(1)); assertEquals(now - 60_000, it.getLong(2)); assertTrue(it.isNull(3))
        }
    }

    @Test fun sinceWhenHistoryOpensOriginalCounterEditorRepeatedly() = counterHistory(CounterModes.SINCE_WHEN)
    @Test fun countdownHistoryOpensOriginalCounterEditorRepeatedly() = counterHistory(CounterModes.COUNTDOWN)

    private fun counterHistory(mode: String) {
        val title = "Historycounter" + System.nanoTime()
        val counter = runBlocking {
            val dao = database.sinceWhenCounterDao()
            val id = dao.insert(SinceWhenCounterEntity(title = title, description = "Synthetic editor QA",
                initialTimestamp = System.currentTimeMillis() + if (mode == CounterModes.COUNTDOWN) 86_400_000 else -86_400_000,
                createdAt = System.currentTimeMillis(), mode = mode))
            requireNotNull(dao.get(id))
        }
        openHistoryEditorTwice(HubEntityRef("since_when", "counter", counter.canonicalId), CounterModes.module(mode),
            title, "sincewhen-title") {
            compose.onNodeWithText(context.getString(com.gernalix.personalhub.core.ui.R.string.since_when_editor_cancel)).performClick()
        }
        assertEquals(counter, runBlocking { database.sinceWhenCounterDao().get(counter.id) })
    }

    private fun openHistoryEditorTwice(ref: HubEntityRef, module: String, title: String, tag: String, cancel: () -> Unit) {
        val (event, transaction) = eventFor(ref)
        val row = "history-row-semantic:$transaction:$module"
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            repeat(2) { attempt ->
                if (attempt > 0) {
                    await("module-history-tab")
                    compose.onNodeWithTag("module-history-tab").performClick()
                    await("history-query")
                    compose.onNodeWithTag("history-query").performTextReplacement(title)
                }
                await(row)
                tapEntryBody(row)
                await(tag)
                compose.onNodeWithTag(tag).assertIsDisplayed()
                compose.onNode(hasSetTextAction() and hasText(title)).assertExists()
                cancel()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    @Test fun wordPulseHistoryEditsSessionEnvelopeWithoutChangingTypingSamples() {
        val now = System.currentTimeMillis() / 60_000 * 60_000 + 45_678
        val original = com.wordpulse.app.data.WordSession(UUID.randomUUID().toString(), now - 3_600_000, now - 1_800_000)
        val word = runBlocking {
            val dao = database.wordPulseDao()
            dao.insertSession(original)
            val draft = com.wordpulse.app.data.WordEntry(originalWord = "Historyfixture", normalizedWord = "historyfixture",
                createdAtUtcMs = now - 2_400_000, sessionId = original.id, typingStartedAtUtcMs = now - 2_402_000,
                submittedAtUtcMs = now - 2_400_000, typingDurationMs = 2_000, fatigueScore = 25)
            draft.copy(id = dao.insertWord(draft))
        }
        val (event, tx) = eventFor(HubEntityRef("wordpulse", "word_session", original.id))
        val row = "history-row-semantic:$tx:wordpulse"
        val before = com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput(original.startedAtUtcMs)
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            await(row); tapEntryBody(row); await("wordpulse-session-start")
            compose.onNodeWithTag("wordpulse-session-start").assertTextContains(before)
            compose.onNodeWithTag("wordpulse-session-cancel").performClick()
            await("module-history-tab"); compose.onNodeWithTag("module-history-tab").performClick()
            await("history-query"); compose.onNodeWithTag("history-query").performTextReplacement("Typing session")
            await(row); tapEntryBody(row); await("wordpulse-session-start")
            val invalid = com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput(now - 2_000_000)
            compose.onNodeWithTag("wordpulse-session-start").performTextReplacement(invalid)
            val save = context.getString(com.wordpulse.app.R.string.session_editor_save)
            awaitStableButton(save); compose.onNodeWithTag("wordpulse-session-save").performClick()
            await("wordpulse-session-error")
            assertEquals(original, runBlocking { database.wordPulseDao().getSession(original.id) })
            val widened = com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput(original.startedAtUtcMs - 60_000)
            compose.onNodeWithTag("wordpulse-session-start").performTextReplacement(widened)
            awaitStableButton(save); compose.onNodeWithTag("wordpulse-session-save").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("wordpulse-session-editor").fetchSemanticsNodes().isEmpty() }
            val expected = original.copy(startedAtUtcMs = com.gernalix.personalhub.core.hubcontext.parseHubDateTime(widened))
            assertEquals(expected, runBlocking { database.wordPulseDao().getSession(original.id) })
            assertEquals(word, runBlocking { database.wordPulseDao().getWordById(word.id) })
            compose.onNodeWithTag("module-history-tab").performClick()
            await("history-mode-records"); compose.onNodeWithTag("history-mode-records").performClick()
            val record = "history-row-record:${original.id}"
            await(record); tapEntryBody(record); await("wordpulse-session-start")
            compose.onNodeWithTag("wordpulse-session-start").assertTextContains(widened)
            compose.onNodeWithTag("wordpulse-session-cancel").performClick()
            assertEquals(expected, runBlocking { database.wordPulseDao().getSession(original.id) })
        }
    }

    @Test fun tagHistoryOpensAtomicEditorAndPreservesLinksWhenRejectingDuplicatesAndSaving() {
        initializeHubContextRuntime(context)
        val engine = com.gernalix.personalhub.core.hubcontext.HubContextRuntime.tags()
        val suffix = System.nanoTime().toString()
        val name = "Historytag" + suffix
        val tag = runBlocking { engine.createStable("history-tag/$suffix?legacy#identity", HubTagNamespaces.GLOBAL, name) }
        // Capture the creation before alias and assignment events change the most recent row.
        val (event, transaction) = eventFor(HubEntityRef("tags", "tag", tag.id))
        val duplicate = "Taken" + suffix
        val owner = runBlocking { requireNotNull(PeopleHubAdapter(context).create(HubCreateRequest("Tagowner" + suffix))) }
        runBlocking {
            engine.create(HubTagNamespaces.GLOBAL, duplicate)
            engine.addAlias(tag.id, "Keptalias" + suffix)
            engine.assign(owner.ref, listOf(tag.id))
        }
        val before = runBlocking { requireNotNull(database.hubTagDao().tag(tag.id)) }
        val aliases = runBlocking { engine.aliases(tag.id) }
        val row = "history-row-semantic:$transaction:tags"
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            await(row)
            tapEntryBody(row)
            await("tag-editor-name")
            compose.onNodeWithTag("tag-editor-name").assertTextContains(name)
            compose.onNodeWithTag("tag-editor-cancel").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("tag-editor").fetchSemanticsNodes().isEmpty() }
            assertEquals(before, runBlocking { database.hubTagDao().tag(tag.id) })
            await("module-history-tab"); compose.onNodeWithTag("module-history-tab").performClick()
            await("history-query"); compose.onNodeWithTag("history-query").performTextReplacement(name)
            val result = hasTestTag(row) and hasAnyAncestor(hasTestTag("history-results"))
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            // The original creation can be below the newer alias/assignment
            // events. A lazy row does not exist until the list scrolls to it.
            compose.waitUntil(20_000) {
                val list = compose.onAllNodesWithTag("history-results")
                if (list.fetchSemanticsNodes(atLeastOneRootRequired = false).size != 1) {
                    return@waitUntil false
                }
                try {
                    list[0].performScrollToNode(hasTestTag(row))
                    compose.onAllNodes(result).fetchSemanticsNodes().size == 1
                } catch (_: AssertionError) {
                    false // Debounced search can replace the page while scrolling.
                }
            }
            awaitStableNode(result)
            compose.onNode(result).assertIsDisplayed().performTouchInput {
                click(androidx.compose.ui.geometry.Offset(24f, center.y))
            }
            await("tag-editor-name")
            compose.onNodeWithTag("tag-editor-name").performTextReplacement(duplicate)
            compose.onNodeWithTag("tag-editor-description").performTextReplacement("Must not save partially")
            val save = context.getString(R.string.tag_editor_save)
            awaitStableButton(save); compose.onNodeWithTag("tag-editor-save").performClick()
            await("tag-editor-error")
            assertEquals(before, runBlocking { database.hubTagDao().tag(tag.id) })
            compose.onNodeWithTag("tag-editor-name").performTextReplacement(name + " edited")
            compose.onNodeWithTag("tag-editor-description").performTextReplacement("Edited via History")
            awaitStableButton(save); compose.onNodeWithTag("tag-editor-save").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("tag-editor").fetchSemanticsNodes().isEmpty() }
            val saved = runBlocking { requireNotNull(database.hubTagDao().tag(tag.id)) }
            assertEquals(name + " edited", saved.name); assertEquals("Edited via History", saved.description)
            assertEquals(before, saved.copy(name = before.name, normalizedName = before.normalizedName,
                description = before.description, updatedAt = before.updatedAt))
            assertEquals(aliases, runBlocking { engine.aliases(tag.id) })
            assertTrue(runBlocking { engine.tags(owner.ref).any { it.id == tag.id } })
        }
    }

    @Test fun resourceHistoryOpensNoteLinkAndDocumentEditorsAndCancelKeepsOriginals() {
        initializeHubContextRuntime(context)
        val suffix = System.nanoTime().toString()
        val fixtures = listOf(
            HubResource("note/$suffix?opaque#id", HubResourceKinds.NOTE, "Historynote$suffix", "  Original note\nLine two  ", false, 1, 2),
            HubResource("link/$suffix", HubResourceKinds.WEB_URL, "Historylink$suffix", "https://example.org/original", false, 1, 2),
            HubResource("document/$suffix", HubResourceKinds.SAF_DOCUMENT, "Historydocument$suffix", "content://synthetic-provider/document/42", true, 1, 2),
        )
        for (original in fixtures) {
            runBlocking { database.hubResourceDao().insert(original) }
            val ref = HubEntityRef("hub", "resource", original.id)
            openHistoryEditorTwice(ref, "hub", original.title!!, "resource-editor") {
                val title = compose.onNodeWithTag("resource-editor-title")
                title.performTextReplacement("Discard this draft")
                title.assertTextContains("Discard this draft")
                // Cancel is a real touch. Let the dialog settle after the IME changes its bounds.
                androidx.test.espresso.Espresso.closeSoftKeyboard()
                val cancel = hasTestTag("resource-editor-cancel")
                awaitStableNode(cancel)
                compose.onNode(cancel).assertIsDisplayed().assertIsEnabled().performClick()
            }
            assertEquals(original, runBlocking { database.hubResourceDao().resource(original.id) })
            ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
                .setData(HubDeepLinkContract.entityUri(ref, HubDeepLinkContract.ACTION_EDIT))).use {
                await("resource-editor-title")
                compose.onNodeWithTag("resource-editor-title").performTextReplacement(original.title + " edited")
                val nextValue = when (original.kind) {
                    HubResourceKinds.NOTE -> "\n  Edited note exactly  \n"
                    HubResourceKinds.WEB_URL -> "https://example.org/edited"
                    else -> original.value
                }
                if (original.kind == HubResourceKinds.SAF_DOCUMENT) {
                    compose.onNodeWithTag("resource-editor-value").assertDoesNotExist()
                } else compose.onNodeWithTag("resource-editor-value").performTextReplacement(nextValue)
                awaitStableButton(context.getString(R.string.resource_editor_save))
                compose.onNodeWithTag("resource-editor-save").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("resource-editor").fetchSemanticsNodes().isEmpty() }
                val saved = runBlocking { requireNotNull(database.hubResourceDao().resource(original.id)) }
                assertEquals(original.copy(title = original.title + " edited", value = nextValue, updatedAt = saved.updatedAt), saved)
            }
            finishOnlyQaActivities()
        }
    }

    @Test fun resourceUndoFromHistoryRestoresDocumentTitleWithoutGitOrChangingReference() {
        initializeHubContextRuntime(context)
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val suffix = System.nanoTime().toString()
        val original = HubResource("undo-document/$suffix", HubResourceKinds.SAF_DOCUMENT,
            "Undodocument$suffix", "content://synthetic-provider/document/42", true, 1, 2)
        runBlocking {
            database.hubResourceDao().insert(original)
            database.hubResourceDao().update(original.copy(title = "Changed $suffix", updatedAt = 3))
        }
        val (event, transaction) = eventFor(HubEntityRef("hub", "resource", original.id))
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            await("history-row-semantic:$transaction:hub")
            undoFrom("history-row-semantic:$transaction:hub")
            compose.waitUntil(10_000) { runBlocking { database.hubResourceDao().resource(original.id) == original } }
            val changes = com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore.byTransaction(
                database.openHelper.readableDatabase, transaction)
            assertTrue(changes.isNotEmpty()); assertTrue(changes.all { it.revertedBy != null })
            assertFalse(com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine.available(
                database.openHelper.readableDatabase, transaction))
        }
    }

    @Test fun resourceUndoFromForegroundNoticeRestoresExactNoteTextWithoutGit() {
        initializeHubContextRuntime(context)
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val suffix = System.nanoTime().toString()
        val original = HubResource("undo-note/$suffix", HubResourceKinds.NOTE,
            "Undonote$suffix", "  Original text\nSecond line  ", false, 1, 2)
        runBlocking { database.hubResourceDao().insert(original) }
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.entityUri(HubEntityRef("hub", "resource", original.id)))).use {
            awaitStableNode(hasText(original.value))
            // Drain the creation notice before the committed edit that this case actually undoes.
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("hub-feedback-toast").fetchSemanticsNodes().isEmpty() }
            runBlocking { database.hubResourceDao().update(original.copy(value = "Changed note $suffix", updatedAt = 3)) }
            await("hub-feedback-undo")
            compose.onNodeWithTag("hub-feedback-undo").performClick()
            compose.waitUntil(10_000) { runBlocking { database.hubResourceDao().resource(original.id) == original } }
        }
    }

    @Test fun actualDoseButtonForegroundUndoRefundsOnlyEffectiveStockAndRestoresPrescription() {
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val suffix = System.nanoTime().toString()
        val fixtures = runBlocking { listOf(0.0, 0.5).mapIndexed { index, stock ->
            val name = "Undodose$index$suffix"
            val id = database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                type = "integratore", stockCurrent = stock, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = java.time.LocalDate.now().minusDays(1).toEpochDay(),
                forever = true, prn = true))
            val prescription = database.dao().insertPrescription(com.gernalix.sostanze.data.PrescriptionEntity(
                substanceId = id, prescriptionEpochDay = java.time.LocalDate.now().toEpochDay(),
                quantityPrescribed = 3.0, refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
            listOf(id, prescription) to (name to stock)
        } }
        ActivityScenario.launch<android.app.Activity>(Intent().setClassName(context.packageName,
            "com.gernalix.sostanze.MainActivity").setData(HubDeepLinkContract.moduleUri("substances"))).use {
            for ((ids, values) in fixtures) {
                val (name, stock) = values
                awaitStableNode(hasSetTextAction())
                compose.onNode(hasSetTextAction()).performTextReplacement(name)
                await("substance-dose-${ids[0]}")
                compose.onNodeWithTag("substance-dose-${ids[0]}").performClick()
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasText(name, substring = true) and hasAnyAncestor(hasTestTag("hub-feedback-toast"))).fetchSemanticsNodes().isNotEmpty()
                }
                await("hub-feedback-undo")
                compose.onNodeWithTag("hub-feedback-undo").performClick()
                compose.waitUntil(10_000) { runBlocking {
                    database.dao().recentIntakes().none { row -> row.substanceId == ids[0] } &&
                        database.dao().substanceById(ids[0])?.stockCurrent == stock
                } }
                assertEquals(3, runBlocking { requireNotNull(database.dao().prescriptionById(ids[1])).remainingDoses })
            }
        }
    }

    @Test fun actualMacroHistoryUndoRestoresWholeGroupAndPreservesLaterRestock() {
        initializeHubContextRuntime(context)
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val name = "Undomacro" + System.nanoTime()
        val ids = runBlocking { listOf(0.0, 0.5).mapIndexed { index, stock ->
            database.dao().insertSubstance(SubstanceEntity(name = "$name $index", canonicalName = "$name $index",
                type = "integratore", stockCurrent = stock, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = java.time.LocalDate.now().minusDays(1).toEpochDay(), forever = true, prn = true))
        } }
        runBlocking {
            val macro = database.dao().upsertMacro(com.gernalix.sostanze.data.MacroEntity(name = name))
            ids.forEach { database.dao().upsertMacroItem(com.gernalix.sostanze.data.MacroItemEntity(macroId = macro, substanceId = it)) }
        }
        ActivityScenario.launch<android.app.Activity>(Intent().setClassName(context.packageName,
            "com.gernalix.sostanze.MainActivity").setData(HubDeepLinkContract.moduleUri("substances"))).use {
            compose.waitUntil(15_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
            awaitStableNode(hasText(name))
            val macro = hasClickAction() and hasAnyDescendant(hasText(name))
            compose.onNode(macro).performScrollTo().performClick()
            compose.waitUntil(25_000) { runBlocking { database.dao().recentIntakes().count { row -> row.substanceId in ids } == 2 } }
            val intake = runBlocking { database.dao().recentIntakes().first { it.substanceId == ids[0] } }
            val (event, transaction) = eventFor(HubEntityRef("substances", "intake", intake.canonicalId))
            runBlocking { ids.forEach { database.dao().updateStock(it, 10.0) } }
            ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
                .setData(HubDeepLinkContract.eventUri(event))).use {
                await("history-row-semantic:$transaction:substances")
                undoFrom("history-row-semantic:$transaction:substances")
                compose.waitUntil(10_000) { runBlocking { database.dao().recentIntakes().none { row -> row.substanceId in ids } } }
                assertEquals(10.0, runBlocking { requireNotNull(database.dao().substanceById(ids[0])).stockCurrent }, 0.0)
                assertEquals(10.5, runBlocking { requireNotNull(database.dao().substanceById(ids[1])).stockCurrent }, 0.0)
            }
        }
    }

    @Test fun actualIntakeDeletionUndoRestoresSameReceiptAndPrescription() {
        check(PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%' LIMIT 1",
        ).use { !it.moveToFirst() })
        val name = "Undodeletion" + System.nanoTime()
        val (substance, prescription) = runBlocking {
            val id = database.dao().insertSubstance(SubstanceEntity(name = name, canonicalName = name.lowercase(),
                type = "integratore", stockCurrent = 0.5, stockUnit = "mg", dosePerIntake = 2.0,
                doseUnit = "mg", dailyFrequency = 1, startEpochDay = java.time.LocalDate.now().minusDays(1).toEpochDay(), forever = true, prn = true))
            id to database.dao().insertPrescription(com.gernalix.sostanze.data.PrescriptionEntity(
                substanceId = id, prescriptionEpochDay = java.time.LocalDate.now().toEpochDay(), quantityPrescribed = 3.0,
                refillEveryMonths = 1, packageDoseCount = 3, remainingDoses = 3, doseMg = 2.0))
        }
        ActivityScenario.launch<android.app.Activity>(Intent().setClassName(context.packageName,
            "com.gernalix.sostanze.MainActivity").setData(HubDeepLinkContract.moduleUri("substances"))).use {
            awaitStableNode(hasSetTextAction())
            compose.onNode(hasSetTextAction()).performTextReplacement(name)
            await("substance-dose-$substance")
            compose.onNodeWithTag("substance-dose-$substance").performClick()
            compose.waitUntil(10_000) { runBlocking { database.dao().recentIntakes().count { row -> row.substanceId == substance } == 1 } }
            val original = runBlocking { database.dao().recentIntakes().single { row -> row.substanceId == substance } }
            awaitStableNode(hasTestTag("substance-dose-$substance"))
            compose.onNodeWithTag("substance-dose-$substance").performTouchInput { longClick() }
            await("intake-delete-${original.id}")
            compose.onNodeWithTag("intake-delete-${original.id}").performClick()
            await("intake-delete-confirm")
            compose.onNodeWithTag("intake-delete-confirm").performClick()
            compose.waitUntil(10_000) { runBlocking { database.dao().intakeById(original.id) == null } }
            assertEquals(0.5, runBlocking { requireNotNull(database.dao().substanceById(substance)).stockCurrent }, 0.0)
            assertEquals(3, runBlocking { requireNotNull(database.dao().prescriptionById(prescription)).remainingDoses })
            val deletedMessage = "Deleted intake"
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText(deletedMessage, substring = true) and hasAnyAncestor(hasTestTag("hub-feedback-toast"))).fetchSemanticsNodes().isNotEmpty()
            }
            await("hub-feedback-undo")
            compose.onNodeWithTag("hub-feedback-undo").performClick()
            compose.waitUntil(10_000) { runBlocking { database.dao().intakeById(original.id) == original } }
            assertEquals(0.0, runBlocking { requireNotNull(database.dao().substanceById(substance)).stockCurrent }, 0.0)
            assertEquals(2, runBlocking { requireNotNull(database.dao().prescriptionById(prescription)).remainingDoses })
        }
    }

    @Test fun timerEditorUndoRestoresDatabaseAndAlreadyOpenRuntimeWithoutRewritingSnapshot() {
        val title = "Undotimer" + System.nanoTime()
        val now = System.currentTimeMillis()
        val sql = database.openHelper.writableDatabase
        val values = android.content.ContentValues().apply {
            put("title", title); put("start_ms", now - 120_000); put("end_ms", now - 60_000)
            put("created_at_ms", now); put("updated_at_ms", now)
        }
        val id = sql.insert("sessions", android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT, values)
        val canonical = CanonicalIdentityCapsule(context).canonicalId("sessions", id)
        val (event, transaction) = eventFor(HubEntityRef("timer", "session", canonical))
        ActivityScenario.launch<HubDeepLinkActivity>(Intent(context, HubDeepLinkActivity::class.java)
            .setData(HubDeepLinkContract.eventUri(event))).use {
            await("history-row-semantic:$transaction:timer")
            tapEntryBody("history-row-semantic:$transaction:timer")
            await("timer-session-editor")
            compose.waitUntil(15_000) { timerRuntimeTitle(id) == title }
            compose.onNode(hasSetTextAction() and hasText(title)).performTextReplacement(title + " changed")
            val save = context.getString(com.example.multitimetracker.R.string.salva)
            awaitStableNode(hasContentDescription(save))
            compose.onNodeWithContentDescription(save).performClick()
            compose.waitUntil(10_000) { timerRuntimeTitle(id) == title + " changed" }
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(title + " changed", substring = true) and hasAnyAncestor(hasTestTag("hub-feedback-toast"))).fetchSemanticsNodes().isNotEmpty()
            }
            await("hub-feedback-undo")
            val originalSnapshot = sql.query("SELECT json FROM snapshot WHERE id=1").use { c -> if(c.moveToFirst()) c.getString(0) else null }
            compose.onNodeWithTag("hub-feedback-undo").performClick()
            compose.waitUntil(10_000) { timerRuntimeTitle(id) == title }
            sql.query("SELECT title,start_ms,end_ms FROM sessions WHERE id=?", arrayOf(id)).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(title, c.getString(0))
                assertEquals(now - 120_000, c.getLong(1)); assertEquals(now - 60_000, c.getLong(2))
            }
            val afterSnapshot = sql.query("SELECT json FROM snapshot WHERE id=1").use { c -> if(c.moveToFirst()) c.getString(0) else null }
            assertEquals(originalSnapshot, afterSnapshot)
        }
    }

    private fun timerRuntimeTitle(id: Long): String? {
        var title: String? = null
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .firstOrNull { it is com.example.multitimetracker.MainActivity } as? androidx.activity.ComponentActivity
            if (activity != null) {
                val vm = androidx.lifecycle.ViewModelProvider(activity)[com.example.multitimetracker.MainViewModel::class.java]
                title = vm.sessionOwnerCapsule.runtimeStateValue().chronologySessions.firstOrNull { it.id == id }?.title
            }
        }
        return title
    }

    private fun eventFor(ref: HubEntityRef): Pair<String, String> = database.openHelper.readableDatabase.query(
        "SELECT event_id,transaction_id FROM mutation_events WHERE entity_kind=? AND canonical_id=? ORDER BY occurred_at DESC,sequence DESC LIMIT 1",
        arrayOf("${ref.moduleId}/${ref.entityKind}", ref.canonicalId),
    ).use { c -> check(c.moveToFirst()) { "Owned fixture did not produce its canonical mutation event" }; c.getString(0) to c.getString(1) }

    private fun tapEntryBody(tag: String) {
        // The Details and Undo buttons are distinct actions on the right; tap the entry body.
        compose.onNodeWithTag(tag).performTouchInput { click(androidx.compose.ui.geometry.Offset(24f, center.y)) }
    }

    private fun undoFrom(row: String) {
        val button = hasTestTag("history-undo") and hasAnyAncestor(hasTestTag(row)) and
            hasText(context.getString(R.string.activity_undo))
        awaitStableNode(button)
        compose.onNode(button).performScrollTo().assertIsEnabled().performClick()
    }

    private fun awaitStableButton(label: String) {
        awaitStableNode(hasText(label))
    }

    private fun awaitStableNode(matcher: SemanticsMatcher) {
        var bounds: androidx.compose.ui.geometry.Rect? = null
        var lastChange = android.os.SystemClock.uptimeMillis()
        var changes = 0
        compose.waitUntil(20_000) {
            val current = compose.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false)
                .singleOrNull()?.boundsInRoot ?: return@waitUntil false
            if (current != bounds) {
                bounds = current; lastChange = android.os.SystemClock.uptimeMillis(); changes++
            }
            android.os.SystemClock.uptimeMillis() - lastChange >= 250
        }
        println("INTAKE_DIAGNOSTIC save_layout_positions=$changes")
    }

    private fun await(tag: String) {
        try {
            compose.waitUntil(15_000) {
                try { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                catch (error: IllegalStateException) {
                    if (error.message?.startsWith("No compose hierarchies") == true) false else throw error
                }
            }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            println("EDITOR_DIAGNOSTIC missing_tag=$tag")
            instrumentation.runOnMainSync {
                println("EDITOR_DIAGNOSTIC resumed=" + ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filter { it.packageName == context.packageName }.map { it.javaClass.name })
            }
            runCatching {
                val key = androidx.compose.ui.semantics.SemanticsProperties.TestTag
                println("EDITOR_DIAGNOSTIC tags=" + compose.onAllNodes(SemanticsMatcher.keyIsDefined(key), useUnmergedTree = true)
                    .fetchSemanticsNodes().map { it.config[key] }.take(25))
            }
            throw error
        }
    }
}
