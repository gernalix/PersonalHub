package com.gernalix.personalhub

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.luoghi.capsules.mapviewer.MapViewerCapsule
import com.gernalix.luoghi.capsules.mapviewer.OsmAndReference
import com.gernalix.luoghi.data.PlaceRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Shared real external-map scenario; concrete runners retain distinct device guards. */
abstract class OsmAndExploreQaScenario {
    protected abstract fun verifyTarget(context: Context)

    /** Follow the documented map integration only on the fresh, account-free QA88 image. */
    private fun enableDisposableLayer(device: UiDevice, label: String) {
        val map = "net.osmand"
        check(device.wait(Until.hasObject(By.pkg(map)), 20_000)) { "Expected map activity" }
        val menu = By.res(map, "map_menu_button")
        val wizard = By.res(map, "skip_button")
        val terms = By.res(map, "terms_of_service_description")
        val deny = By.res("com.android.permissioncontroller", "permission_deny_button")
        // The map menu is still present in the accessibility tree behind the
        // welcome screen. Never open it until the foreground layer has gone.
        var clear = 0
        for (pass in 1..16) {
            device.waitForIdle(1_000)
            val permission = device.findObject(deny)
            val skip = device.findObject(wizard)
            val dismiss = device.findObject(By.pkg(map).text(
                java.util.regex.Pattern.compile("(?i)No,? thanks|Not now|Later")))
            when {
                permission != null -> permission.click()
                skip != null -> {
                    check(skip.text.orEmpty().trim().lowercase() in setOf("skip", "skip download", "skip setup")) {
                        "Unexpected map setup action"
                    }
                    skip.click()
                }
                device.hasObject(terms) -> Unit
                dismiss != null -> dismiss.click()
                device.hasObject(menu) -> {
                    clear++
                    if (clear >= 2) break
                    android.os.SystemClock.sleep(500)
                    continue
                }
            }
            clear = 0
            android.os.SystemClock.sleep(500)
        }
        check(clear >= 2 && !device.hasObject(wizard) && !device.hasObject(terms)) { "Expected unobstructed map menu" }
        requireNotNull(device.findObject(menu)) { "Expected map menu" }.click()
        device.waitForIdle(2_000)
        val plugins = By.pkg(map).text("Plugins")
        fun reveal(selector: androidx.test.uiautomator.BySelector): androidx.test.uiautomator.UiObject2? {
            repeat(10) {
                device.wait(Until.findObject(selector), 1_000)?.let { return it }
                val panel = device.findObjects(By.pkg(map).scrollable(true)).maxByOrNull { it.visibleBounds.height() }
                    ?: return null
                if (!panel.scroll(androidx.test.uiautomator.Direction.DOWN, 0.65f)) {
                    return device.wait(Until.findObject(selector), 1_000)
                }
            }
            return null
        }
        requireNotNull(reveal(plugins)) { "Expected plugins menu" }.click()
        val app = By.res(map, "plugin_name").text(label)
        val name = requireNotNull(reveal(app)) { "Expected QA map entry" }
        fun control(row: androidx.test.uiautomator.UiObject2): androidx.test.uiautomator.UiObject2 {
            var parent = row.parent
            val logo = By.res(map, "plugin_logo")
            while (parent != null && !parent.hasObject(logo)) parent = parent.parent
            return requireNotNull(parent?.findObjects(logo)?.singleOrNull()) { "Expected one QA map control" }
        }
        val toggle = control(name)
        check(toggle.contentDescription == "Enable") { "Expected inactive QA map entry" }
        toggle.click()
        device.waitForIdle(2_000)
        check(control(requireNotNull(device.wait(Until.findObject(app), 5_000))).contentDescription == "Disable") {
            "Expected enabled QA map entry"
        }
        device.pressBack()
        check(device.wait(Until.hasObject(menu), 10_000)) { "Expected return to map" }
    }

    @Test fun externalMapShowsTemporaryReferenceAndReturnsToPersonalHub() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        verifyTarget(context)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val repository = PlaceRepository(context)
        val ids = mutableListOf<String>()
        try {
            ids += repository.savePlace(null, "PH QA East", null, 55.6761, 12.5733, 75.0, null, "Temporary QA")
            ids += repository.savePlace(null, "PH QA West", null, 55.6761, 12.5633, 75.0, null, "Temporary QA")
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName)), 10_000))
            val personalHubTask = context.getSystemService(android.app.ActivityManager::class.java).appTasks
                .first { it.taskInfo?.baseActivity?.packageName == context.packageName }
            context.startActivity(MapViewerCapsule.exploreMapIntent(context,
                OsmAndReference(55.6761, 12.5683, "PH QA Reference"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (InstrumentationRegistry.getArguments().getString("setupDisposableMap") == "true") {
                check(context.packageName == "com.gernalix.personalhub.qa88")
                check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("goldfish", "ranchu"))
                val open = By.pkg(context.packageName).text("Open OsmAnd")
                if (device.wait(Until.hasObject(open), 12_000)) {
                    val ownLabel = context.applicationInfo.loadLabel(context.packageManager).toString()
                    val instructions = context.getString(com.gernalix.luoghi.R.string.places_osmand_permission_help, ownLabel)
                    check(device.hasObject(By.pkg(context.packageName).text(instructions))) { "Expected map guidance" }
                    device.findObject(open).click()
                    enableDisposableLayer(device, ownLabel)
                    personalHubTask.moveToFront()
                    requireNotNull(device.wait(Until.findObject(By.pkg(context.packageName).text("Try again")), 10_000)) {
                        "Expected map retry"
                    }.click()
                }
            }
            assertTrue("The real OsmAnd map did not open", device.wait(Until.hasObject(By.pkg("net.osmand")), 25_000))
            assertNotNull("Reference label missing in real OsmAnd", device.wait(Until.findObject(By.textContains("PH QA Reference")), 10_000))
            assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "osmand-reference.png")))
            assertTrue("OsmAnd settings cover the map; a reference sheet alone cannot prove markers",
                !device.hasObject(By.text("Plugins")) && !device.hasObject(By.text("Nothing found")))
            device.pressBack()
            // OsmAnd owns its own pre-existing task/back stack. Returning through Recents
            // must resume PH's waiting map entry and release the temporary layer.
            personalHubTask.moveToFront()
            assertTrue("Return to PersonalHub failed", device.wait(Until.hasObject(By.pkg(context.packageName)), 10_000))
        } finally {
            ids.forEach { repository.deletePlace(it) }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class OsmAndExploreQaDeviceTest : OsmAndExploreQaScenario() {
    override fun verifyTarget(context: Context) {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.MODEL.contains("sdk", ignoreCase = true))
    }
}

@RunWith(AndroidJUnit4::class)
class OsmAndExplorePixelQaDeviceTest : OsmAndExploreQaScenario() {
    override fun verifyTarget(context: Context) {
        check(context.packageName == "com.gernalix.personalhub.qa")
        check(Build.MANUFACTURER.equals("Google", true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
    }

    @Test fun optionalMapAccessShowsTheMapOrActionablePermissionInstructions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        verifyTarget(context)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName)), 10_000))
        val task = context.getSystemService(android.app.ActivityManager::class.java).appTasks
            .first { it.taskInfo?.baseActivity?.packageName == context.packageName }
        context.startActivity(MapViewerCapsule.exploreMapIntent(context,
            OsmAndReference(55.6761, 12.5683, "PH QA permission reference"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val help = context.getString(com.gernalix.luoghi.R.string.places_osmand_permission_help,
            context.applicationInfo.loadLabel(context.packageManager))
        assertTrue("Expected either the real optional map or actionable permission guidance",
            device.wait(Until.hasObject(By.pkg("net.osmand")), 5_000) ||
                device.wait(Until.hasObject(By.text(help)), 20_000))
        if (device.hasObject(By.text(help))) {
            assertNotNull(device.findObject(By.text(context.getString(
                com.gernalix.luoghi.R.string.places_osmand_allow_map_access))))
        }
        task.moveToFront()
        device.pressBack()
    }
}
