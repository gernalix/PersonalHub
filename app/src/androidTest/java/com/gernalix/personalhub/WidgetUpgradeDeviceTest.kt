package com.gernalix.personalhub

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RemoteViews
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.multitimetracker.R as TimerR
import com.example.multitimetracker.core.quickevent.DefaultQuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.hub.TimerQuickEventEntryHubAdapter
import com.example.multitimetracker.model.QuickEventMacroAction
import com.example.multitimetracker.widget.QuickEventWidgetClickActivity
import com.example.multitimetracker.widget.QuickEventWidgetPrefs
import com.example.multitimetracker.widget.QuickEventWidgetProvider
import com.example.multitimetracker.widget.QuickSessionWidgetClickActivity
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.R as SubstancesR
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.widget.SubstancesWidgetClickActivity
import com.gernalix.sostanze.widget.SubstancesWidgetPrefs
import com.gernalix.sostanze.widget.SubstancesWidgetProvider
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** One installation across APKs. Only the first APK may allocate or configure widgets. */
class WidgetUpgradeDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager by lazy { AppWidgetManager.getInstance(context) }
    private val fixture by lazy { context.getSharedPreferences("widget-upgrade-qa", 0) }
    private val version get() = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    private val events = DefaultQuickEventCore(context)
    private val sessions = DefaultSessionCore(context)
    private val db get() = PersonalHubDatabase.get(context)
    private lateinit var host: AppWidgetHost

    private data class Widget(
        val key: String, val provider: Class<*>, val click: Class<*>,
        val layout: Int, val root: Int, val label: Int, val title: String,
    )
    private fun event(key: String) = Widget(key, QuickEventWidgetProvider::class.java,
        QuickEventWidgetClickActivity::class.java, TimerR.layout.widget_quick_event,
        TimerR.id.widgetQuickEventRoot, TimerR.id.widgetQuickEventLabel, "QA $key")
    private fun substance(key: String) = Widget(key, SubstancesWidgetProvider::class.java,
        SubstancesWidgetClickActivity::class.java, SubstancesR.layout.widget_substances_action,
        SubstancesR.id.widgetSubstancesRoot, SubstancesR.id.widgetSubstancesLabel, "QA $key")
    private val template = event("template")
    private val macro = event("macro")
    private val first = substance("first").copy(title = "T")
    private val second = substance("second")
    private val session = Widget("session", QuickSessionWidgetProvider::class.java,
        QuickSessionWidgetClickActivity::class.java, TimerR.layout.widget_quick_task,
        TimerR.id.widgetRoot, TimerR.id.widgetLabel, context.getString(TimerR.string.widget_quick_task_symbol))
    private val widgets = listOf(first, second, template, macro, session)
    private val Widget.id get() = fixture.getInt(key, AppWidgetManager.INVALID_APPWIDGET_ID)
    private val Widget.target get() = fixture.getLong("target-$key", -1L)

    private fun checkpoint(message: String) {
        Log.i("WidgetUpgradeQA", "NV $version · $message")
    }

    @Before fun setUp() {
        assertEquals("com.gernalix.personalhub.qa", context.packageName)
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertTrue(DatabaseStartupGate.status(context).ready)
        val providers = manager.installedProviders.map { it.provider }.filter { it.packageName == context.packageName }
        assertEquals("Every installed provider needs an upgrade fixture",
            widgets.map { ComponentName(context, it.provider) }.toSet(), providers.toSet())
        host = AppWidgetHost(context, 762453)
        host.startListening()
    }

    @After fun stop() {
        if (::host.isInitialized) host.stopListening()
    }

    @Test fun bindOnPreviousVersion() = runBlocking {
        assertTrue("The QA host must start empty", host.appWidgetIds.isEmpty() && fixture.all.isEmpty())
        checkpoint("Creating synthetic targets")
        val eventId = events.insertTemplate(template.title, emptySet(), 1, false, emptyList())
        val otherId = events.insertTemplate("QA other", emptySet(), 2, false, emptyList())
        val macroId = events.insertMacro(macro.title, emptySet(), 3, false,
            listOf(QuickEventMacroAction(0, eventId, 0), QuickEventMacroAction(0, otherId, 1)))
        val save = fixture.edit().putLong("version", version)
            .putString("profile", DatabaseProfiles.activeProfileId(context))
            .putLong("target-template", eventId).putLong("target-macro", macroId).putLong("other", otherId)
        for (widget in listOf(first, second)) {
            val result = SostanzeRepository(db).saveSubstance(SubstanceEntity(
                name = widget.title, type = SubstanceTypes.FARMACO, stockCurrent = 4.0,
                stockUnit = "mg", dosePerIntake = 2.0, doseUnit = "mg", dailyFrequency = 10,
                startEpochDay = LocalDate.now().minusDays(1).toEpochDay(), forever = true, prn = true,
            ))
            save.putLong("target-${widget.key}", (result as SubstanceSaveOutcome.Saved).id)
        }
        for (widget in widgets) {
            val id = host.allocateAppWidgetId()
            instrumentation.uiAutomation.adoptShellPermissionIdentity(android.Manifest.permission.BIND_APPWIDGET)
            try {
                assertTrue(manager.bindAppWidgetIdIfAllowed(id, ComponentName(context, widget.provider)))
            } finally {
                instrumentation.uiAutomation.dropShellPermissionIdentity()
            }
            save.putInt(widget.key, id)
        }
        check(save.commit())
        checkpoint("Allocated all original launcher IDs")
        val idle = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cmd activity wait-for-broadcast-idle")
        ).use { it.bufferedReader().readText() }
        assertTrue("Widget binding did not finish", idle.contains("All broadcast queues are idle!"))
        UiDevice.getInstance(instrumentation).wakeUp()
        launchHost().use { scenario ->
            lateinit var launcher: ComponentActivity
            scenario.onActivity { launcher = it }
            for (widget in widgets) {
                if (widget != session) configure(launcher, widget)
            }
        }
        val views = boundViews()
        awaitConfigured(views)
        assertNoActions()
        // Keep T exactly as the old launcher received it. Its sibling and the other
        // providers must also work if the launcher loses its cached views and click targets.
        // A listening host may miss a transient callback while the old app refreshes.
        // Read back the system's cached RemoteViews through fresh host views, as
        // a launcher reconnecting after process death would do.
        host.stopListening()
        for (widget in widgets.filter { it != first }) {
            manager.updateAppWidget(widget.id, blankViews(widget))
        }
        val cached = boundViews()
        awaitConfigured(cached.filterKeys { it == first })
        for ((widget, view) in cached.filterKeys { it != first }) {
            awaitView("blank cached ${widget.key}") {
                view.findViewById<TextView>(widget.label)?.text?.isEmpty() == true &&
                    view.findViewById<View>(widget.root)?.hasOnClickListeners() == false
            }
        }
        checkpoint("Kept T intact and invalidated the remaining cached views")
    }

    private fun blankViews(widget: Widget) = RemoteViews(context.packageName, widget.layout).apply {
        setTextViewText(widget.label, "")
        setOnClickPendingIntent(widget.root, null)
    }

    @Test fun existingWidgetsWorkAfterUpgrade() = runBlocking {
        val source = requireNotNull(InstrumentationRegistry.getArguments().getString("widgetSource")).toLong()
        assertTrue("Expected an older APK", source in 1L until version)
        assertEquals("Wrong widget creation version", source, fixture.getLong("version", -1L))
        assertEquals(fixture.getString("profile", null), DatabaseProfiles.activeProfileId(context))
        // Inspect Android's stored views before foreground lifecycle callbacks can repair them.
        // No provider calls, new bindings or configuration writes on this side of install -r.
        val views = boundViews()
        awaitConfigured(views)
        assertEquals(QuickEventTarget.Template(template.target), QuickEventWidgetPrefs.read(context, template.id))
        assertEquals(QuickEventTarget.Macro(macro.target), QuickEventWidgetPrefs.read(context, macro.id))
        for (widget in listOf(first, second)) assertEquals(widget.target, SubstancesWidgetPrefs.read(context, widget.id))
        assertNoActions()
        checkpoint("Recovered all original widgets from NV $source before any foreground activity")
        host.stopListening()
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp()
        launchHost().use { scenario ->
            scenario.onActivity { activity ->
                val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                views.values.forEach { root.addView(it, LinearLayout.LayoutParams(-1, 200)) }
                activity.setContentView(root)
            }
            if (device.wait(Until.hasObject(By.text("App updated to v$version")), 10_000)) {
                requireNotNull(device.findObject(By.res("android", "button1"))).click()
            }
            val sql = db.openHelper.writableDatabase
            val refused = context.getString(SubstancesR.string.widget_substances_write_failed)
            assertNotEquals("T added", refused)
            for (operation in listOf(
                "intake_events WHEN NEW.substance_id = ${first.target}",
                "mutation_events WHEN NEW.event_type = 'substances.intake.created'",
            )) {
                sql.execSQL("CREATE TEMP TRIGGER ignore_intake BEFORE INSERT ON $operation BEGIN SELECT RAISE(IGNORE); END")
                try {
                    tapWithToast(first, views.getValue(first), refused)
                    assertNoActions()
                    checkpoint("Rejected missing ${operation.substringBefore(' ')} write without consuming stock")
                } finally {
                    sql.execSQL("DROP TRIGGER ignore_intake")
                }
            }
            sql.execSQL("CREATE TEMP TRIGGER ignore_event BEFORE INSERT ON quick_event_entries " +
                "WHEN NEW.title = '${template.title}' BEGIN SELECT RAISE(IGNORE); END")
            try {
                tapWithToast(template, views.getValue(template), "Could not confirm the event. Check Events before trying again.")
                assertNoActions()
            } finally {
                sql.execSQL("DROP TRIGGER ignore_event")
            }
            tapWithToast(first, views.getValue(first), "T added")
            val intake = db.dao().intakePage(first.target, 2, 0).single()
            assertEquals(2.0, intake.dose, 0.0)
            assertEquals("mg", intake.doseUnit)
            assertEquals(1.0, intake.quantity, 0.0)
            assertEquals(2.0, requireNotNull(db.dao().substanceById(first.target)).stockCurrent, 0.0)
            assertTrue(db.dao().intakePage(second.target, 1, 0).isEmpty())
            historyTransaction(intake.id)
            check(fixture.edit().putLong("intake", intake.id).commit())
            checkpoint("T added matched exactly one 2 mg intake and its History event")

            tapWithToast(template, views.getValue(template), "${template.title} added")
            val direct = events.readSnapshot().entries.single()
            assertEquals(template.title, direct.title)
            assertEquals(template.target, direct.templateId)
            assertNull(direct.macroId)
            assertEquals(direct, events.readScreenSnapshot(50).entries.single())
            val found = TimerQuickEventEntryHubAdapter(context).search(template.title, 10).single()
            assertEquals(template.title, found.label)
            check(fixture.edit().putLong("direct", direct.id).putString("search", found.ref.canonicalId).commit())
            tap(macro, views.getValue(macro))
            val entries = events.readSnapshot().entries
            assertEquals(3, entries.size)
            assertEquals(setOf(template.target, fixture.getLong("other", -1L)),
                entries.filter { it.macroId == macro.target }.map { it.templateId }.toSet())
            tap(second, views.getValue(second))
            for (widget in listOf(first, second)) {
                assertEquals(1, db.dao().intakePage(widget.target, 2, 0).size)
                assertEquals(2.0, requireNotNull(db.dao().substanceById(widget.target)).stockCurrent, 0.0)
            }
            assertTrue(sessions.readAllSessions().isEmpty())
            tap(session, views.getValue(session))
            assertEquals(sessions.readAllSessions().single().id, sessions.readRunningSessions().single().id)
            assertEquals(3, events.readSnapshot().entries.size)
            checkpoint("Verified the second substance, event, macro and running session")
        }
        verifyVisibleIntake(fixture.getLong("intake", -1L))
    }

    @Test fun actionsSurviveProcessRestart() = runBlocking {
        assertSavedActions()
        // Simulate a launcher losing RemoteViews without sending a provider update.
        // Opening the app must repair all five and must not replay any action.
        val views = boundViews()
        // After force-stop, Android may still be unmasking the provider. Install the
        // lost launcher state synchronously, before any delayed system update can race it.
        instrumentation.runOnMainSync {
            for ((widget, view) in views) {
                view.updateAppWidget(blankViews(widget))
                assertEquals("", view.findViewById<TextView>(widget.label).text.toString())
            }
        }
        checkpoint("Verified blank launcher views after restart")
        launchHost().use { awaitConfigured(views) }
        assertSavedActions()
        checkpoint("Recovered all views without replaying actions")
        verifyVisibleIntake(fixture.getLong("intake", -1L))
    }

    private fun launchHost() = ActivityScenario.launch<ComponentActivity>(Intent().setClassName(
        context, "com.gernalix.personalhub.WidgetHostQaActivity"))

    private suspend fun assertSavedActions() {
        val direct = requireNotNull(events.readEntryById(fixture.getLong("direct", -1L)))
        assertEquals(template.title, direct.title)
        assertEquals(template.target, direct.templateId)
        assertNull(direct.macroId)
        val searchId = requireNotNull(fixture.getString("search", null))
        assertTrue(TimerQuickEventEntryHubAdapter(context).search(template.title, 10).any {
            it.ref.canonicalId == searchId && it.label == template.title
        })
        assertEquals(3, events.readSnapshot().entries.size)
        assertEquals(2, events.readSnapshot().entries.count { it.macroId == macro.target })
        assertEquals(1, sessions.readRunningSessions().size)
        assertEquals(fixture.getLong("intake", -1L), db.dao().intakePage(first.target, 2, 0).single().id)
        for (widget in listOf(first, second)) {
            assertEquals(1, db.dao().intakePage(widget.target, 2, 0).size)
            assertEquals(2.0, requireNotNull(db.dao().substanceById(widget.target)).stockCurrent, 0.0)
        }
    }

    private fun historyTransaction(id: Long): String =
        db.openHelper.readableDatabase.query(
            """SELECT m.transaction_id FROM mutation_events m JOIN intake_events i
                ON m.entity_id = CAST(i.id AS TEXT) AND m.canonical_id = i.canonical_id
                WHERE m.event_type = 'substances.intake.created' AND m.entity_kind = 'substances/intake'
                AND i.id = ? AND i.substance_id = ?""",
            arrayOf(id, first.target),
        ).use { cursor ->
            assertEquals("One History receipt must identify this exact intake", 1, cursor.count)
            check(cursor.moveToFirst())
            cursor.getString(0)
        }

    private fun awaitTag(tag: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    /** Exercise the screens a user opens, with no event ID or forced search result. */
    private fun verifyVisibleIntake(id: Long) {
        val row = "history-row-semantic:${historyTransaction(id)}:substances"
        for ((screen, uri) in listOf(
            "History" to HubDeepLinkContract.searchUri(),
            "Substances History" to HubDeepLinkContract.moduleHistoryUri("substances"),
        )) {
            ActivityScenario.launch<HubDeepLinkActivity>(
                Intent(context, HubDeepLinkActivity::class.java).setData(uri)
            ).use {
                awaitTag("history-loaded-count")
                compose.onNodeWithTag("history-results").performScrollToNode(hasTestTag(row))
                awaitTag(row)
                // The operation, dose and substance can be separate links in the same card.
                for (part in listOf("Recorded", "2 mg", "T")) {
                    val text = hasText(part, substring = true) and hasAnyAncestor(hasTestTag(row))
                    compose.onNode(text, useUnmergedTree = true).assertIsDisplayed()
                }
                checkpoint("Displayed the matching T intake in $screen")
            }
        }
        ActivityScenario.launch<Activity>(Intent().setClassName(context, "com.gernalix.sostanze.MainActivity")
            .setData(HubDeepLinkContract.moduleUri("substances"))).use {
            val menu = "dose-menu-${first.target}"
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(menu).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(menu).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag(menu).performClick()
            val manage = context.getString(SubstancesR.string.manage_intakes)
            compose.waitUntil(10_000) { compose.onAllNodesWithText(manage).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(manage).performClick()
            awaitTag("intake-delete-$id")
            compose.onNodeWithText("Manage intakes: T").assertIsDisplayed()
            checkpoint("Displayed the same intake in Manage intakes for T")
        }
    }

    /** Follow the same configure intent and result contract as a launcher on the old APK. */
    private fun configure(launcher: ComponentActivity, widget: Widget) {
        val configure = requireNotNull(manager.getAppWidgetInfo(widget.id)?.configure)
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .setComponent(configure).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget.id)
        val saved = CompletableFuture<ActivityResult>()
        lateinit var request: ActivityResultLauncher<Intent>
        checkpoint("Opening the ${widget.key} picker")
        awaitView("launcher ready for ${widget.key}") { launcher.hasWindowFocus() }
        instrumentation.runOnMainSync {
            request = launcher.activityResultRegistry.register(
                "widget-${widget.id}", ActivityResultContracts.StartActivityForResult()
            ) { saved.complete(it) }
            request.launch(intent)
        }
        try {
            // Wait for this picker to load its actual options. Avoid device-wide idle waits
            // on the blinking search cursor or a separate proxy task for every selection.
            awaitView("choice and save button for ${widget.key}") {
                val picker = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .singleOrNull { it.componentName == configure && it.hasWindowFocus() } ?: return@awaitView false
                val controls = picker.window.decorView.allViews.filterIsInstance<Button>().filter { it.isShown }.toList()
                val choice = controls.filterIsInstance<RadioButton>().singleOrNull {
                    it.text.toString() == widget.title && it.isEnabled
                } ?: return@awaitView false
                val save = controls.single { it !is RadioButton }
                choice.performClick()
                assertTrue(choice.isChecked && save.isEnabled)
                assertTrue(save.performClick())
                true
            }
            val result = saved.get(20, TimeUnit.SECONDS)
            assertEquals(Activity.RESULT_OK, result.resultCode)
            assertEquals(widget.id, requireNotNull(result.data).getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
            checkpoint("Saved ${widget.key} through the original picker")
        } finally {
            instrumentation.runOnMainSync { request.unregister() }
        }
    }

    private fun tapWithToast(widget: Widget, view: AppWidgetHostView, expected: String) {
        val toast = instrumentation.uiAutomation.executeAndWaitForEvent(
            { tap(widget, view) },
            { it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                it.className?.toString() == android.widget.Toast::class.java.name },
            10_000,
        )
        assertTrue("Unexpected toast ${toast.text}", toast.text.any { it.toString() == expected })
    }

    private suspend fun assertNoActions() {
        db.openHelper.readableDatabase.query(
            "SELECT 1 FROM mutation_events WHERE event_type = 'substances.intake.created' LIMIT 1"
        ).use { assertFalse(it.moveToFirst()) }
        assertTrue(events.readSnapshot().entries.isEmpty())
        assertTrue(TimerQuickEventEntryHubAdapter(context).search(template.title, 10).isEmpty())
        assertTrue(sessions.readAllSessions().isEmpty())
        for (widget in listOf(first, second)) {
            assertTrue(db.dao().intakePage(widget.target, 1, 0).isEmpty())
            assertEquals(4.0, requireNotNull(db.dao().substanceById(widget.target)).stockCurrent, 0.0)
        }
    }

    private fun boundViews(): Map<Widget, AppWidgetHostView> {
        assertEquals(widgets.size, host.appWidgetIds.size)
        assertEquals(widgets.map { it.id }.toSet(), host.appWidgetIds.toSet())
        return widgets.associateWith { widget ->
            val info = requireNotNull(manager.getAppWidgetInfo(widget.id)) { "Lost binding for ${widget.key}" }
            assertEquals(ComponentName(context, widget.provider), info.provider)
            lateinit var view: AppWidgetHostView
            instrumentation.runOnMainSync { view = host.createView(context, widget.id, info) }
            view
        }
    }

    private fun awaitConfigured(views: Map<Widget, AppWidgetHostView>) {
        for ((widget, view) in views) {
            awaitView("label and click for ${widget.key}") {
                view.findViewById<TextView>(widget.label)?.text?.toString() == widget.title &&
                    view.findViewById<View>(widget.root)?.hasOnClickListeners() == true
            }
        }
    }

    private fun awaitView(description: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var matched = false
            instrumentation.runOnMainSync { matched = ready() }
            if (matched) return
            SystemClock.sleep(50)
        }
        fail("Did not observe $description")
    }

    private fun tap(widget: Widget, view: AppWidgetHostView) {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val finished = CountDownLatch(1)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity.javaClass == widget.click && stage == Stage.DESTROYED && activity.isFinishing &&
                activity.intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) == widget.id) {
                finished.countDown()
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            awaitView("focused ${widget.key}") {
                val root = view.findViewById<View>(widget.root)
                if (root.isShown && root.hasWindowFocus()) {
                    assertTrue(root.performClick())
                    true
                } else false
            }
            assertTrue("Missing click for ${widget.key}", finished.await(20, TimeUnit.SECONDS))
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
