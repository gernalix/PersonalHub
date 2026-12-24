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
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.activity.ComponentActivity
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Two APKs, one installation. Only the previous version may allocate or configure widgets. */
class WidgetUpgradeDeviceTest {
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
    private val template = event("template").copy(title = "t")
    private val macro = event("macro")
    private val first = substance("first")
    private val second = substance("second")
    private val session = Widget("session", QuickSessionWidgetProvider::class.java,
        QuickSessionWidgetClickActivity::class.java, TimerR.layout.widget_quick_task,
        TimerR.id.widgetRoot, TimerR.id.widgetLabel, context.getString(TimerR.string.widget_quick_task_symbol))
    private val widgets = listOf(template, macro, first, second, session)
    private val Widget.id get() = fixture.getInt(key, AppWidgetManager.INVALID_APPWIDGET_ID)
    private val Widget.target get() = fixture.getLong("target-$key", -1L)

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
        val idle = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cmd activity wait-for-broadcast-idle")
        ).use { it.bufferedReader().readText() }
        assertTrue("Widget binding did not finish", idle.contains("All broadcast queues are idle!"))
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp()
        for (widget in listOf(template, macro, first, second)) configure(device, widget)
        val views = boundViews()
        awaitConfigured(views)
        assertNoActions()
        // Invalidate cached views (including click targets). Merely retaining the old APK's
        // rendering cannot pass the post-replacement check.
        invalidateViews(views)
    }

    private fun invalidateViews(views: Map<Widget, AppWidgetHostView>) {
        for ((widget, view) in views) {
            manager.updateAppWidget(widget.id, RemoteViews(context.packageName, widget.layout).apply {
                setTextViewText(widget.label, "")
                setOnClickPendingIntent(widget.root, null)
            })
            awaitView("blank ${widget.key}") {
                view.findViewById<TextView>(widget.label)?.text?.isEmpty() == true
            }
        }
    }

    @Test fun existingWidgetsWorkAfterUpgrade() = runBlocking {
        assertEquals("Expected an upgrade from NV - 1", version - 1L, fixture.getLong("version", -1L))
        assertEquals(fixture.getString("profile", null), DatabaseProfiles.activeProfileId(context))
        // Inspect Android's stored views before foreground lifecycle callbacks can repair them.
        // No provider calls, new bindings or configuration writes on this side of install -r.
        val views = boundViews()
        awaitConfigured(views)
        assertEquals(QuickEventTarget.Template(template.target), QuickEventWidgetPrefs.read(context, template.id))
        assertEquals(QuickEventTarget.Macro(macro.target), QuickEventWidgetPrefs.read(context, macro.id))
        for (widget in listOf(first, second)) assertEquals(widget.target, SubstancesWidgetPrefs.read(context, widget.id))
        assertNoActions()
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
            // Exercise a silent SQLite refusal on the old binding. The next, separate
            // tap must create exactly one row. Inspect the actual Android toast for both.
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TEMP TRIGGER ignore_t BEFORE INSERT ON quick_event_entries " +
                "WHEN NEW.title = 't' BEGIN SELECT RAISE(IGNORE); END")
            try {
                tapTemplate(views.getValue(template), "Could not confirm the event. Check Events before trying again.")
                assertNoActions()
            } finally {
                sql.execSQL("DROP TRIGGER ignore_t")
            }
            tapTemplate(views.getValue(template), "t added")
            val direct = events.readSnapshot().entries.single()
            assertEquals("t", direct.title)
            assertEquals(template.target, direct.templateId)
            assertNull(direct.macroId)
            assertEquals(direct, events.readScreenSnapshot(50).entries.single())
            val found = TimerQuickEventEntryHubAdapter(context).search("t", 10).single()
            assertEquals("t", found.label)
            check(fixture.edit().putLong("direct", direct.id).putString("search", found.ref.canonicalId).commit())
            tap(macro, views.getValue(macro))
            val entries = events.readSnapshot().entries
            assertEquals(3, entries.size)
            assertEquals(setOf(template.target, fixture.getLong("other", -1L)),
                entries.filter { it.macroId == macro.target }.map { it.templateId }.toSet())
            tap(first, views.getValue(first))
            assertEquals(1, db.dao().intakePage(first.target, 2, 0).size)
            assertTrue(db.dao().intakePage(second.target, 1, 0).isEmpty())
            tap(second, views.getValue(second))
            for (widget in listOf(first, second)) {
                assertEquals(1, db.dao().intakePage(widget.target, 2, 0).size)
                assertEquals(2.0, requireNotNull(db.dao().substanceById(widget.target)).stockCurrent, 0.0)
            }
            assertTrue(sessions.readAllSessions().isEmpty())
            tap(session, views.getValue(session))
            assertEquals(sessions.readAllSessions().single().id, sessions.readRunningSessions().single().id)
            assertEquals(3, events.readSnapshot().entries.size)
        }
    }

    @Test fun actionsSurviveProcessRestart() = runBlocking {
        assertSavedActions()
        // Simulate a launcher losing RemoteViews without sending a provider update.
        // Opening the app must repair all five and must not replay any action.
        val views = boundViews()
        invalidateViews(views)
        launchHost().use { awaitConfigured(views) }
        assertSavedActions()
    }

    private fun launchHost() = ActivityScenario.launch<ComponentActivity>(Intent().setClassName(
        context, "com.gernalix.personalhub.WidgetHostQaActivity"))

    private suspend fun assertSavedActions() {
        val direct = requireNotNull(events.readEntryById(fixture.getLong("direct", -1L)))
        assertEquals("t", direct.title)
        assertEquals(template.target, direct.templateId)
        assertNull(direct.macroId)
        val searchId = requireNotNull(fixture.getString("search", null))
        assertTrue(TimerQuickEventEntryHubAdapter(context).search("t", 10).any {
            it.ref.canonicalId == searchId && it.label == "t"
        })
        assertEquals(3, events.readSnapshot().entries.size)
        assertEquals(2, events.readSnapshot().entries.count { it.macroId == macro.target })
        assertEquals(1, sessions.readRunningSessions().size)
        for (widget in listOf(first, second)) {
            assertEquals(1, db.dao().intakePage(widget.target, 2, 0).size)
            assertEquals(2.0, requireNotNull(db.dao().substanceById(widget.target)).stockCurrent, 0.0)
        }
    }

    /** Follow the same configure intent and result contract as a launcher on the old APK. */
    private fun configure(device: UiDevice, widget: Widget) {
        val configure = requireNotNull(manager.getAppWidgetInfo(widget.id)?.configure)
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .setComponent(configure).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget.id)
        ActivityScenario.launchActivityForResult<ComponentActivity>(intent).use { scenario ->
            requireNotNull(device.wait(Until.findObject(By.text(widget.title)), 15_000)) {
                "Missing choice for ${widget.key}"
            }.click()
            requireNotNull(device.wait(Until.findObject(By.clazz(Button::class.java).enabled(true)), 10_000)) {
                "Cannot save ${widget.key}"
            }.click()
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            assertEquals(widget.id, requireNotNull(result.resultData).getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
        }
    }

    private fun tapTemplate(view: AppWidgetHostView, expected: String) {
        val toast = instrumentation.uiAutomation.executeAndWaitForEvent(
            { tap(template, view) },
            { it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                it.className?.toString() == android.widget.Toast::class.java.name },
            10_000,
        )
        assertTrue("Unexpected toast ${toast.text}", toast.text.any { it.toString() == expected })
    }

    private suspend fun assertNoActions() {
        assertTrue(events.readSnapshot().entries.isEmpty())
        assertTrue(TimerQuickEventEntryHubAdapter(context).search("t", 10).isEmpty())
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
