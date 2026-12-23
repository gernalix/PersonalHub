package com.gernalix.personalhub

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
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
import androidx.test.uiautomator.UiDevice
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.hub.SubstancesWidgetsRuntime
import com.gernalix.sostanze.widget.SubstancesWidgetClickActivity
import com.gernalix.sostanze.widget.SubstancesWidgetPrefs
import com.gernalix.sostanze.widget.SubstancesWidgetProvider
import com.gernalix.sostanze.R as SubstancesR
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SubstancesWidgetHostDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var host: AppWidgetHost
    private val ownedIds = mutableListOf<Int>()
    private val views = mutableMapOf<Int, AppWidgetHostView>()

    @Before fun setUp() {
        assertTrue("Widget recording tests require an isolated QA package",
            context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa(?:\\d+)?")))
        assertTrue("Widget recording tests require an emulator",
            Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        UiDevice.getInstance(instrumentation).wakeUp()
        host = AppWidgetHost(context, 762451)
        host.startListening()
    }

    @After fun tearDown() {
        if (::host.isInitialized) {
            ownedIds.forEach { host.deleteAppWidgetId(it) }
            SubstancesWidgetPrefs.delete(context, ownedIds.toIntArray())
            host.stopListening()
        }
    }

    @Test fun twoWidgetInstancesTargetAndRecordTwoSubstancesOnceEach() = runBlocking {
        val manager = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, SubstancesWidgetProvider::class.java)
        assertNotNull("Substances provider is available to real widget hosts",
            manager.installedProviders.firstOrNull { it.provider == provider })
        val db = PersonalHubDatabase.get(context)
        val repository = SostanzeRepository(db)
        val suffix = UUID.randomUUID().toString().take(8)
        val firstId = save(repository, "Widget QA Alpha $suffix", 0.0)
        val secondId = save(repository, "Widget QA Beta $suffix", 4.0)
        val firstWidget = bindWidget(manager, provider)
        val secondWidget = bindWidget(manager, provider)
        launchHost(manager, listOf(firstWidget, secondWidget)).use {
            SubstancesWidgetPrefs.save(context, firstWidget, firstId)
            SubstancesWidgetPrefs.save(context, secondWidget, secondId)
            SubstancesWidgetsRuntime.restoreActiveProfile(context)
            awaitLabel(firstWidget, "Widget QA Alpha $suffix")
            awaitLabel(secondWidget, "Widget QA Beta $suffix")
            capture("substances-widgets-bound.png")
            tapAndAwaitIntake(db, firstWidget, firstId, "first")
            tapAndAwaitIntake(db, secondWidget, secondId, "second")
            assertEquals(1, db.dao().intakePage(firstId, 2, 0).size)
            assertEquals(1, db.dao().intakePage(secondId, 2, 0).size)
            assertEquals(0.0, db.dao().substanceById(firstId)!!.stockCurrent, 0.0)
            assertEquals(2.0, db.dao().substanceById(secondId)!!.stockCurrent, 0.0)
        }
    }

    @Test fun blankBoundWidgetIsRehydratedWithoutRecordingAnIntake() = runBlocking {
        val manager = AppWidgetManager.getInstance(context)
        val db = PersonalHubDatabase.get(context)
        val title = "Widget QA Restore ${UUID.randomUUID().toString().take(8)}"
        val target = save(SostanzeRepository(db), title, 4.0)
        val id = bindWidget(manager, ComponentName(context, SubstancesWidgetProvider::class.java))
        SubstancesWidgetPrefs.save(context, id, target)
        launchHost(manager, listOf(id)).use {
            // Install the blank host fixture synchronously. A manager update is
            // asynchronous and can race the intentional foreground recovery,
            // restoring the label before the test can observe its blank setup.
            instrumentation.runOnMainSync {
                views.getValue(id).updateAppWidget(
                    RemoteViews(context.packageName, SubstancesR.layout.widget_substances_action).apply {
                        setTextViewText(SubstancesR.id.widgetSubstancesLabel, "")
                    },
                )
                assertEquals("", views.getValue(id).findViewById<TextView>(SubstancesR.id.widgetSubstancesLabel).text.toString())
            }
            val before = db.dao().recentIntakes().count { it.substanceId == target }
            SubstancesWidgetsRuntime.restoreActiveProfile(context)
            awaitLabel(id, title)
            capture("substances-widget-rehydrated.png")
            assertNotNull(manager.getAppWidgetInfo(id))
            assertEquals(target, SubstancesWidgetPrefs.read(context, id))
            assertEquals(before, db.dao().recentIntakes().count { it.substanceId == target })
            instrumentation.runOnMainSync {
                assertTrue(views.getValue(id).findViewById<android.view.View>(SubstancesR.id.widgetSubstancesRoot).hasOnClickListeners())
            }
        }
    }

    private fun bindWidget(manager: AppWidgetManager, provider: ComponentName): Int {
        val id = host.allocateAppWidgetId()
        ownedIds += id
        instrumentation.uiAutomation.adoptShellPermissionIdentity(android.Manifest.permission.BIND_APPWIDGET)
        try {
            assertTrue("The QA widget is bound to its actual provider", manager.bindAppWidgetIdIfAllowed(id, provider))
        } finally {
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
        assertNotNull(manager.getAppWidgetInfo(id))
        return id
    }

    private fun launchHost(manager: AppWidgetManager, ids: List<Int>): ActivityScenario<ComponentActivity> {
        val scenario = ActivityScenario.launch<ComponentActivity>(Intent().setClassName(
            context, "com.gernalix.personalhub.WidgetHostQaActivity"))
        scenario.onActivity { activity ->
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            ids.forEach { id ->
                val view = host.createView(activity, id, requireNotNull(manager.getAppWidgetInfo(id)))
                views[id] = view
                root.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 240))
            }
            activity.setContentView(root)
        }
        return scenario
    }

    private fun awaitLabel(id: Int, expected: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var matches = false
            instrumentation.runOnMainSync {
                matches = views[id]?.findViewById<TextView>(SubstancesR.id.widgetSubstancesLabel)?.text?.toString() == expected
            }
            if (matches) return
            SystemClock.sleep(50)
        }
        fail("Actual bound widget did not display its expected label")
    }

    private suspend fun tapAndAwaitIntake(
        db: PersonalHubDatabase,
        widgetId: Int,
        target: Long,
        label: String,
    ) {
        // A write can be visible while the translucent click activity is still on top.
        // Wait for the real host, send one tap, then observe the matching activity exit.
        assertEquals(target, SubstancesWidgetPrefs.read(context, widgetId))
        assertEquals(0, db.dao().intakePage(target, 1, 0).size)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val launched = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is SubstancesWidgetClickActivity &&
                activity.intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID) == widgetId
            ) {
                if (stage == Stage.CREATED) launched.countDown()
                if (stage == Stage.DESTROYED && activity.isFinishing) closed.countDown()
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var clicked = false
            while (!clicked && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    val root = views.getValue(widgetId).findViewById<android.view.View>(SubstancesR.id.widgetSubstancesRoot)
                    if (root.isShown && root.hasWindowFocus()) {
                        assertTrue("The $label widget lost its click listener", root.performClick())
                        clicked = true
                    }
                }
                if (!clicked) kotlinx.coroutines.delay(50)
            }
            assertTrue("The host did not regain focus for the $label widget", clicked)
            assertTrue("The $label PendingIntent did not open the matching widget activity", launched.await(10, TimeUnit.SECONDS))
            assertTrue("The $label widget activity did not finish", closed.await(10, TimeUnit.SECONDS))
            assertNotNull("The $label widget did not record its intake", db.dao().lastIntakeFor(target))
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.waitForIdle(100, 3_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        java.io.File(requireNotNull(context.getExternalFilesDir(null)), name).outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private suspend fun save(
        repository: SostanzeRepository,
        name: String,
        stock: Double
    ): Long =
        (repository.saveSubstance(
            SubstanceEntity(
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
        ) as SubstanceSaveOutcome.Saved).id
}
