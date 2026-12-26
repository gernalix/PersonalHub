package com.gernalix.soldi

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.gernalix.common.settings.ProductTheme
import com.gernalix.common.settings.SettingsActivity
import com.gernalix.common.settings.SettingsApplication
import com.gernalix.common.storage.EpochMillis
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BankDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<SettingsActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as SettingsApplication
    private val profiles get() = app.backups.profiles
    private lateinit var scope: String
    private lateinit var profile: String
    private var time = 1797753600527L
    private val name = "fixture-" + UUID.randomUUID()
    private val token = UUID.randomUUID().toString()
    private fun access() = BankAccess(app, "https://example.invalid/api/v1", name)
    @Volatile private var schedule = false
    private var count = 0
    private var hook: ((BankQuery) -> BankResponse?)? = null
    private val api = BankApi { query, credential ->
        assertTrue(credential == token)
        count++
        hook?.invoke(query) ?: sample(query)
    }
    private fun sample(query: BankQuery): BankResponse {
        val stamp = EpochMillis.instant(time - 500L)
        val cache = """"cache":{"fetched_at":"$stamp","stale":false,"complete":true}"""
        val account = query.path.split("/").getOrNull(2).orEmpty()
        val first = account == "bankA"
        val currency = if (first) "EUR" else "DKK"
        return BankResponse(200, when (query) {
            BankQuery.Accounts -> """{$cache,"accounts":[
                {"account_id":"bankA","bank":"River Bank","currencies":["EUR"]},
                {"account_id":"bankB","bank":"City Bank","currencies":["DKK"]}]}"""
            is BankQuery.Balances -> """{$cache,"account_id":"$account","balances":[
                {"type":"ITBD","currency":"$currency","amount":"${if (first) "1234.56" else "900.00"}","last_changed_at":"$stamp"}]}"""
            is BankQuery.Movements -> """{$cache,"account_id":"$account",
                "pagination":{"page":1,"page_size":100,"total":1,"complete":true,"next_page":null},
                "transactions":[{"transaction_id":"same-id","currency":"$currency","amount":"-23.45",
                    "status":"${if (first) "BOOK" else "PDNG"}","direction":"DBIT",
                    "description":"${if (first) "Paper shop" else "Metro pass"}","booking_date":"2026-12-19"}]}"""
        })
    }

    private fun controller() = BankCoordinator(app, profiles, access(), api, BankSchedule { schedule = it }) { time }

    @Before fun init() {
        check(app.packageName.endsWith(".qa") && BuildConfig.BANK_SERVICE.isEmpty())
        check(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.MODEL.contains("sdk", true))
        check(InstrumentationRegistry.getArguments().getString("synthetic") == "true")
        val created = profiles.create("Sample " + UUID.randomUUID().toString().take(6))
        profiles.switchTo(created.id)
        profile = created.id
        scope = profiles.serviceScope()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(15000) { ui.onAllNodesWithText("Home banking").fetchSemanticsNodes().isNotEmpty() }
    }

    @After fun clean() {
        access().disconnect(false)
        app.getSharedPreferences(name, 0).edit().clear().commit()
    }

    @Test fun encryptedCredentialNoConsentByDefaultAndOneBudgetEvenAfterReconnect() {
        val banks = controller()
        assertFalse(banks.state(profile, scope, BankFilter()).automatic)
        banks.connect(scope, token)
        assertFalse(schedule)
        assertEquals(BankResult.CANCELLED, banks.pull(true))
        assertEquals(0, count)
        val prefs = app.getSharedPreferences(name, 0).all
        assertTrue(prefs.values.none { it.toString().contains(token) })
        assertTrue(access().token() == token)
        banks.automatic(scope, true)
        assertTrue(schedule)
        assertEquals(BankResult.SAVED, banks.pull(true))
        assertEquals(5, count)
        val previous = profiles.revision()
        val result = banks.state(profile, scope, BankFilter()).data
        assertEquals(2, result.accounts.size)
        assertEquals(2, result.movements.size)
        assertEquals(2, result.balances.size)
        assertEquals(1, profiles.bankOverview(profile, BankFilter(query = "paper")).movements.size)
        assertEquals(1, profiles.bankOverview(profile, BankFilter(status = "PDNG")).movements.size)
        assertEquals(1, profiles.bankOverview(profile, BankFilter(account = "bankB")).movements.size)
        assertEquals(time, result.pulledAtMs)
        assertEquals(time - 500, result.balances.first().changedAtMs)
        profiles.read(profile) {
            rawQuery("SELECT typeof(fetched_at_ms),typeof(pulled_at_ms) FROM bank_reading", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("integer", it.getString(0))
                assertEquals("integer", it.getString(1))
            }
        }
        val destination = File(app.cacheDir, name).apply { mkdirs() }
        val file = profiles.capture(destination).files.first { profiles.inspectDetached(it).id == profile }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(token))
        destination.deleteRecursively()
        banks.disconnect(scope)
        assertFalse(schedule)
        banks.connect(scope, token)
        assertEquals(BankResult.WAIT, controller().pull(false, scope))
        assertEquals(previous, profiles.revision())
        assertEquals(5, count)
        banks.disconnect(scope)
        banks.clear(profile, scope)
        assertTrue(profiles.bankOverview(profile, BankFilter()).movements.isEmpty())
    }

    @Test fun rejectionAndServerLimitsKeepTheValidCopy() {
        val banks = controller()
        banks.connect(scope, token)
        banks.automatic(scope, true)
        assertEquals(BankResult.SAVED, banks.pull(true))
        val prior = profiles.revision()
        time += SIX_HOURS_MS
        hook = { if ("/bankB/" in it.path) BankResponse(429, retryAfter = "90000") else null }
        assertEquals(BankResult.LIMITED, banks.pull(false, scope))
        assertEquals(9, count)
        assertEquals(time + 90000000, access().quota().eligibleMs)
        time += DAY_MS
        assertEquals(BankResult.WAIT, controller().pull(true))
        assertEquals(9, count)
        assertEquals(prior, profiles.revision())
        time += SIX_HOURS_MS
        hook = { BankResponse(403) }
        assertEquals(BankResult.RECONNECT, banks.pull(true))
        assertFalse(schedule)
        assertNull(access().session)
        assertEquals(prior, profiles.revision())
        assertEquals(2, profiles.bankOverview(profile, BankFilter()).movements.size)
    }

    @Test fun cancellationAndProfileChangeStopRequestsAndPreventCrossProfileWrites() {
        val banks = controller()
        banks.connect(scope, token)
        banks.automatic(scope, true)
        hook = { banks.automatic(scope, false); null }
        assertEquals(BankResult.CANCELLED, banks.pull(true))
        assertEquals(1, count)
        assertFalse(schedule)
        assertTrue(profiles.bankOverview(profile, BankFilter()).accounts.isEmpty())
        time += SIX_HOURS_MS
        banks.automatic(scope, true)
        val next = profiles.create("Clean " + UUID.randomUUID().toString().take(6))
        hook = {
            if (count == 6) profiles.switchTo(next.id)
            else assertEquals(BankResult.BUSY, banks.pull(false, scope))
            null
        }
        assertEquals(BankResult.CANCELLED, banks.pull(true))
        assertEquals(6, count)
        assertEquals(BankResult.CANCELLED, banks.pull(true))
        assertTrue(profiles.bankOverview(next.id, BankFilter()).movements.isEmpty())
        profiles.switchTo(profile)
        assertTrue(profiles.bankOverview(profile, BankFilter()).movements.isEmpty())
    }

    @Test fun unchangedStaleOrEmptyReadsNeverReplaceSavedFinancialData() {
        val banks = controller()
        banks.connect(scope, token)
        banks.automatic(scope, true)
        assertEquals(BankResult.SAVED, banks.pull(true))
        val original = profiles.revision()
        val previous = banks.state(profile, scope, BankFilter()).data
        val initial = EpochMillis.instant(time - 500L).toString()
        time += SIX_HOURS_MS
        hook = { query ->
            val same = sample(query)
            same.copy(json = same.json.replace(EpochMillis.instant(time - 500L).toString(), initial))
        }
        assertEquals(BankResult.UNCHANGED, banks.pull(false, scope))
        assertEquals(original, profiles.revision())
        time += SIX_HOURS_MS
        hook = { query ->
            val stale = sample(query)
            stale.copy(json = stale.json.replace(EpochMillis.instant(time - 500L).toString(),
                EpochMillis.instant(time - DAY_MS).toString()))
        }
        assertEquals(BankResult.INCOMPLETE, banks.pull(true))
        time += SIX_HOURS_MS
        hook = { query ->
            assertEquals(BankQuery.Accounts, query)
            val stamp = EpochMillis.instant(time - 500L)
            BankResponse(200, """{"cache":{"fetched_at":"$stamp","stale":false,"complete":true},"accounts":[]}""")
        }
        assertEquals(BankResult.INCOMPLETE, banks.pull(true))
        assertEquals(BankResult.WAIT, controller().pull(false, scope))
        assertEquals(16, count)
        assertEquals(original, profiles.revision())
        assertEquals(previous, banks.state(profile, scope, BankFilter()).data)
        assertEquals(4, access().quota().attemptsMs.size)
    }

    @Test fun uniqueAndroidWorkAndCancellation() {
        val tasks = WorkSchedule(app)
        val manager = WorkManager.getInstance(app)
        fun jobs() = manager.getWorkInfosForUniqueWork(BankWorker.UNIQUE).get(15, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        try {
            tasks.enable(true)
            tasks.enable(true)
            val work = jobs().single()
            assertTrue(work.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
            assertEquals(0, count)
        } finally { tasks.enable(false) }
        assertTrue(jobs().isEmpty())
    }


    private fun show(label: String): SemanticsNodeInteraction {
        ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        return ui.onAllNodesWithText(label)[0].performScrollTo().assertIsDisplayed()
    }
    private fun capture(step: String) {
        val device = UiDevice.getInstance(instrumentation)
        ui.waitForIdle()
        SystemClock.sleep(160)
        check(device.currentPackageName == app.packageName)
        val directory = File(app.cacheDir, "review").apply { mkdirs() }
        assertTrue(device.takeScreenshot(File(directory, step + ".png")))
    }

    @Test fun screenSeparatesConnectionFromConsentAndSupportsImmediateStop() {
        val banks = controller()
        banks.connect(scope, token)
        time = EpochMillis.now()
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                ProductTheme {
                    androidx.compose.material3.Surface {
                        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Home banking", style = MaterialTheme.typography.headlineSmall)
                            BankScreen(banks, profile, scope)
                        }
                    }
                }
            }
        }
        show("Automatic pull").assertIsOff().performClick()
        ui.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertFalse(schedule)
        show("Automatic pull").assertIsOff().performClick()
        capture("20-consent")
        ui.onNodeWithText("Enable").assertIsDisplayed().performClick()
        ui.waitUntil(10000) { access().enabled }
        ui.waitUntil(10000) { ui.onAllNodes(isOn()).fetchSemanticsNodes().isNotEmpty() }
        show("Automatic pull").assertIsOn()
        assertTrue(schedule)
        assertEquals(0, count)
        assertEquals(BankResult.SAVED, banks.pull(true))
        ui.waitUntil(10000) { ui.onAllNodesWithText("Saved a complete copy.").fetchSemanticsNodes().isNotEmpty() }
        show("Automatic pull").assertIsOn()
        capture("21-connected")
        show("Automatic pull").performClick()
        ui.waitUntil(10000) { !access().enabled && !schedule }
        assertFalse(schedule)
        assertEquals(BankResult.CANCELLED, banks.pull(true))
    }

    @Test fun nativeBankScreenAndOfflineData() {
        show("Home banking").performClick()
        show("Automatic pull").assertIsNotEnabled()
        capture("17-banks")
        ui.onNodeWithContentDescription("Back").performClick()
        val banks = controller()
        banks.connect(scope, token)
        assertEquals(BankResult.SAVED, banks.pull(false, scope))
        banks.disconnect(scope)
        show("Home banking").performClick()
        show("1234.56 EUR")
        ui.onAllNodesWithText("ankB", substring = true).assertCountEquals(0)
        capture("18-balances")
        show("Paper shop")
        show("Metro pass")
        capture("19-movements")
        show("Pending").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("Paper shop").fetchSemanticsNodes().isEmpty() }
        show("Metro pass")
        show("Delete saved bank data").performClick()
        ui.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertEquals(2, profiles.bankOverview(profile, BankFilter()).movements.size)
    }
}
