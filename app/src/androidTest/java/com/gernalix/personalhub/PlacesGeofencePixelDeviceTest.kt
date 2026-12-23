package com.gernalix.personalhub

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.work.WorkManager
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult
import com.gernalix.luoghi.capsules.location.FusedLocationCapsule
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PlacesGeofencePixelDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device get() = UiDevice.getInstance(instrumentation)
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val question get() = notifications.activeNotifications.singleOrNull { it.tag == "places:geofence:question" }
    private val monitor get() = notifications.activeNotifications.singleOrNull { it.notification.channelId == "places_departure_monitor" }

    @Test
    fun backgroundCheckoutUsesRealFusedFixesAndWaitsForConfirmation(): Unit = runBlocking {
        requireIsolatedPixel()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        val screenWasOn = device.isScreenOn
        try {
            assertTrue("Start with the Pixel screen on", screenWasOn)
            launchPlaces()
            val fix = preciseLocation()
            Log.i(TAG, "Precise fused fix acquired on Pixel")
            val place = PlaceEntity(uuid = FIXTURE, nickname = "Departure QA", lat = fix.latitude,
                lon = fix.longitude, radiusM = 120.0)
            check(preferences.edit().putBoolean("enabled", true).putBoolean("quick_departure_enabled", true).commit())
            dao.upsertPlace(place)
            val rule = PlaceGeofenceConfigEntity(placeUuid = FIXTURE, enabled = true, enterEnabled = true, exitEnabled = true)
            dao.upsertGeofenceConfig(rule)
            assertNull(monitor)
            PlaceRepository(context).recordManualCheckIn(FIXTURE, System.currentTimeMillis() - 2_000L)
            await("active visit starts foreground service") { monitor != null }
            WorkManager.getInstance(context).cancelUniqueWork("places-restore-geofences").result.get(10, TimeUnit.SECONDS)
            PlaceGeofenceRegistrar(context, dao).removeGeofences()
            waitWithoutQuestion()
            assertTrue(device.pressHome())
            device.sleep()
            assertFalse(device.isScreenOn)

            // Move only the artificial zone. The stationary Pixel keeps using its real
            // location and the user's device-wide location settings are never modified.
            val moveStarted = SystemClock.elapsedRealtime()
            val offsetLatitude = fix.latitude + if (fix.latitude < 89.99) 0.008 else -0.008
            dao.upsertPlace(place.copy(lat = offsetLatitude))
            await("adaptive question at screen off", 85_000L) {
                question != null && dao.listGeofenceTransitionLogForBackup().any { it.transition == "EXIT_ADAPTIVE" }
            }
            val latency = SystemClock.elapsedRealtime() - moveStarted
            assertFalse(device.isScreenOn)
            assertEquals("Have you left Departure QA?", question?.notification?.extras?.getCharSequence("android.title")?.toString())
            assertEquals(1, dao.listEvents().size)
            assertEquals(1, dao.listGeofenceTransitionLogForBackup().count { it.transition == "EXIT_ADAPTIVE" })
            Log.i(TAG, "Screen-off question after moving fixture: latency_ms=$latency")

            val yes = checkNotNull(question?.notification?.actions?.singleOrNull { it.title.toString() == "Yes" })
            yes.actionIntent.send()
            await("confirmation closes visit and stops service") {
                dao.listEvents().size == 2 && question == null && monitor == null
            }
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), dao.listEvents().sortedBy { it.timestamp }.map { it.eventType })
            Log.i(TAG, "Checkout confirmed exactly once; service stopped")
        } finally {
            check(preferences.edit().putBoolean("quick_departure_enabled", false).commit())
            context.stopService(Intent().setClassName(context.packageName,
                "com.gernalix.luoghi.capsules.geofence.ActiveDepartureService"))
            PlaceGeofenceRegistrar(context, dao).removeGeofences()
            if (screenWasOn && !device.isScreenOn) device.wakeUp()
        }
    }

    @Test
    fun nativeDwellAtFiveMinutesAndQuickDepartureCanBeDisabled(): Unit = runBlocking {
        requireIsolatedPixel()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        val registrar = PlaceGeofenceRegistrar(context, dao)
        val screenWasOn = device.isScreenOn
        try {
            assertTrue("Start with the Pixel screen on", screenWasOn)
            launchPlaces()
            val fix = preciseLocation()
            val place = PlaceEntity(uuid = FIXTURE, nickname = "Arrival QA", lat = fix.latitude,
                lon = fix.longitude, radiusM = 150.0)
            check(preferences.edit().putBoolean("enabled", true).putInt("dwell_minutes", 5)
                .putBoolean("quick_departure_enabled", true).commit())
            WorkManager.getInstance(context).cancelUniqueWork("places-restore-geofences").result.get(10, TimeUnit.SECONDS)
            dao.upsertPlace(place)
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = FIXTURE))
            val registerStarted = SystemClock.elapsedRealtime()
            assertEquals(PlaceGeofenceResult.Success, registrar.reconcile(refreshAnchor = true))
            assertTrue(device.pressHome())
            device.sleep()
            assertFalse(device.isScreenOn)
            assertNull(monitor)
            try {
                await("native five-minute dwell at screen off", 435_000L) {
                    question != null && dao.listGeofenceTransitionLogForBackup().any { it.transition == "DWELL" }
                }
            } catch (timeout: TimeoutCancellationException) {
                val transitions = dao.listGeofenceTransitionLogForBackup()
                    .filter { it.placeUuid == FIXTURE }.groupingBy { it.transition }.eachCount()
                throw AssertionError("Native dwell timeout. QA transitions=$transitions; questionPosted=${question != null}", timeout)
            }
            val latency = SystemClock.elapsedRealtime() - registerStarted
            assertTrue("Arrival should honor five-minute dwell", latency >= 295_000L)
            assertFalse(device.isScreenOn)
            assertEquals("Are you at Arrival QA?", question?.notification?.extras?.getCharSequence("android.title")?.toString())
            assertTrue(dao.listEvents().isEmpty())
            Log.i(TAG, "Screen-off native dwell after fence registration: latency_ms=$latency")

            checkNotNull(question?.notification?.actions?.singleOrNull { it.title.toString() == "Yes" }).actionIntent.send()
            await("native check-in confirmation") { dao.listEvents().size == 1 && question == null }
            assertEquals("CHECK_IN", dao.listEvents().single().eventType)
            await("eligible confirmed visit starts foreground service") { monitor != null }
            checkNotNull(monitor?.notification?.actions?.single()).actionIntent.send()
            await("monitoring action disables quick checkout") {
                !preferences.getBoolean("quick_departure_enabled", true) && monitor == null
            }
            assertNull(question)
            assertEquals("CHECK_IN", dao.listEvents().single().eventType)
            assertEquals(PlaceGeofenceResult.Success, registrar.reconcile(refreshAnchor = true))
            Log.i(TAG, "Quick departure disabled during active visit; native registrar still succeeds")
        } finally {
            check(preferences.edit().putBoolean("quick_departure_enabled", false).commit())
            registrar.removeGeofences()
            if (screenWasOn && !device.isScreenOn) device.wakeUp()
        }
    }

    @Test
    fun simulatedRouteExercisesNativeDwellAndQuickDeparture(): Unit = runBlocking {
        requireIsolatedPixel(requireReadyDatabase = false)
        check(InstrumentationRegistry.getArguments().getString("geofenceMockLocationAuthorized") == "true")
        val screenWasOn = device.isScreenOn
        assertTrue("Start with the Pixel screen on", screenWasOn)
        launchPlacesShortcut()
        await("isolated Places package in foreground") { device.currentPackageName == context.packageName }
        val startup = DatabaseStartupGate.status(context)
        if (!startup.ready) {
            val database = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
            val detail = runCatching { DatabaseVault.validate(context, database) }.exceptionOrNull()
            throw IllegalStateException("Isolated Places database unavailable (schema=${startup.currentVersion}, required=${startup.requiredVersion}, reason=${startup.reason})", detail)
        }
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        val registrar = PlaceGeofenceRegistrar(context, dao)
        val providers = mutableListOf<String>()
        val mockOp = mockShell("cmd appops get com.android.shell android:mock_location")
        check("No operations." in mockOp || "MOCK_LOCATION: default" in mockOp)
        check("provider [mock]" !in mockShell("dumpsys location"))
        var mockEnabled = false
        try {
            val origin = preciseLocation()
            val radiusM = 120.0
            val accuracyM = 8.0
            val place = PlaceEntity(uuid = FIXTURE, nickname = "Route QA", lat = origin.latitude,
                lon = origin.longitude, radiusM = radiusM)
            check(preferences.edit().putBoolean("enabled", true).putInt("dwell_minutes", 5)
                .putBoolean("quick_departure_enabled", true).commit())
            WorkManager.getInstance(context).cancelUniqueWork("places-restore-geofences").result.get(10, TimeUnit.SECONDS)
            dao.upsertPlace(place)
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = FIXTURE))

            mockShell("cmd appops set com.android.shell android:mock_location allow")
            mockEnabled = true
            check("MOCK_LOCATION: allow" in mockShell("cmd appops get com.android.shell android:mock_location"))
            for (provider in listOf("gps", "network")) {
                mockShell("cmd location providers add-test-provider $provider")
                providers += provider
                mockShell("cmd location providers set-test-provider-enabled $provider true")
            }
            check("provider [mock]" in mockShell("dumpsys location"))
            val direction = if (origin.latitude >= 89.99) -1 else 1
            fun latitudeAt(offsetM: Double) = origin.latitude + direction * offsetM / 111_320.0
            fun distanceAt(offsetM: Double) =
                GeoSearch.distanceMeters(origin.latitude, origin.longitude, latitudeAt(offsetM), origin.longitude)
            fun fix(offsetM: Double): Long {
                val injectedAt = SystemClock.elapsedRealtime()
                for (provider in providers) {
                    mockShell("cmd location providers set-test-provider-location $provider --location ${latitudeAt(offsetM)},${origin.longitude} --accuracy $accuracyM")
                }
                return injectedAt
            }
            suspend fun step(offsetM: Double, interval: Long): Long {
                val injectedAt = fix(offsetM)
                delay(interval)
                return injectedAt
            }
            suspend fun hold(offsetM: Double, phase: String, timeout: Long, ready: suspend () -> Boolean) {
                try {
                    withTimeout(timeout) {
                        while (!ready()) step(offsetM, 2_000L)
                    }
                } catch (timeout: TimeoutCancellationException) {
                    val counts = dao.listGeofenceTransitionLogForBackup().groupingBy { it.transition }.eachCount()
                    throw AssertionError("$phase timed out: QA transitions=$counts; questionPosted=${question != null}", timeout)
                }
            }
            suspend fun turnScreenOff() {
                if (device.isScreenOn) device.sleep()
                await("Pixel screen off", 5_000L) { !device.isScreenOn }
            }

            step(-200.0, 3_000L)
            fix(-200.0)
            assertEquals(PlaceGeofenceResult.Success, registrar.reconcile(refreshAnchor = true))
            val home = mockShell("cmd package resolve-activity --components -a android.intent.action.MAIN -c android.intent.category.HOME")
            val launcher = checkNotNull(ComponentName.unflattenFromString(home)) { "Android did not resolve a Home activity" }
            mockShell("input keyevent KEYCODE_HOME")
            assertTrue("The launcher did not become visible", device.wait(Until.hasObject(By.pkg(launcher.packageName).depth(0)), 8_000L))
            turnScreenOff()
            for (offset in -200..200 step 40) {
                step(offset.toDouble(), 4_000L)
                assertNull("A drive-through must not ask for a check-in", question)
            }
            assertTrue(dao.listEvents().isEmpty())
            assertTrue("The journal recorded dwell during the drive-through",
                dao.listGeofenceTransitionLogForBackup().none { it.transition == "DWELL" })
            report("Drive-through at about 36 km/h: no visit question")
            repeat(3) { step(200.0, 3_000L) }

            // Return on foot, then hold the synthetic location for the full dwell.
            var firstPossibleInsideAt: Long? = null
            var displayOnBeforeArrival = false
            for (offset in 200 downTo 0 step 10) {
                val offsetM = offset.toDouble()
                val injectedAt = step(offsetM, 5_000L)
                if (firstPossibleInsideAt == null && distanceAt(offsetM) <= radiusM + accuracyM) {
                    firstPossibleInsideAt = injectedAt
                }
                assertNull("The walking approach alone must not satisfy dwell", question)
                if (device.isScreenOn) displayOnBeforeArrival = true
            }
            hold(0.0, "native arrival", 420_000L) {
                val arrived = question != null
                if (!arrived && device.isScreenOn) displayOnBeforeArrival = true
                arrived && dao.listGeofenceTransitionLogForBackup().any { it.transition == "DWELL" }
            }
            val arrivalLatency = SystemClock.elapsedRealtime() - checkNotNull(firstPossibleInsideAt)
            assertTrue("Native question arrived before five minutes from the first potentially inside fix",
                arrivalLatency >= 295_000L)
            assertEquals("Are you at Route QA?", question?.notification?.extras?.getCharSequence("android.title")?.toString())
            assertTrue(dao.listEvents().isEmpty())
            report("Native DWELL after first potentially inside fix: latency_ms=$arrivalLatency " +
                "display_on_before_prompt=$displayOnBeforeArrival display_on_at_prompt=${device.isScreenOn}")
            checkNotNull(question?.notification?.actions?.singleOrNull { it.title.toString() == "Yes" }).actionIntent.send()
            hold(0.0, "check-in and foreground monitoring", 30_000L) {
                dao.listEvents().size == 1 && question == null && monitor != null
            }
            assertEquals("CHECK_IN", dao.listEvents().single().eventType)
            turnScreenOff()

            for (offset in 0..100 step 20) step(offset.toDouble(), 4_000L)
            for (offset in listOf(116.0, 124.0, 116.0, 124.0, 116.0, 124.0)) {
                step(offset, 4_000L)
                assertNull("Boundary jitter within fix uncertainty must not ask for a check-out", question)
            }
            report("Boundary jitter within location uncertainty: no checkout question")
            for (offset in 120 downTo 0 step 20) step(offset.toDouble(), 4_000L)

            suspend fun leaveZone(): Pair<Int, Long> {
                var firstConfidentOutsideAt: Long? = null
                var stop = 200
                for (offset in 0..200 step 20) {
                    val offsetM = offset.toDouble()
                    val injectedAt = step(offsetM, 4_000L)
                    if (firstConfidentOutsideAt == null && distanceAt(offsetM) > radiusM + accuracyM) {
                        firstConfidentOutsideAt = injectedAt
                    }
                    if (question != null) {
                        stop = offset
                        break
                    }
                }
                hold(stop.toDouble(), "check-out", 75_000L) { question != null }
                val latency = SystemClock.elapsedRealtime() - checkNotNull(firstConfidentOutsideAt)
                assertEquals("Have you left Route QA?", question?.notification?.extras?.getCharSequence("android.title")?.toString())
                return stop to latency
            }

            val (turnaround, firstCheckoutLatency) = leaveZone()
            val displayOnAtFirstCheckout = device.isScreenOn
            assertEquals(1, dao.listEvents().size)
            turnScreenOff()
            for (offset in turnaround downTo 0 step 20) step(offset.toDouble(), 4_000L)
            hold(0.0, "reentry withdraws pending check-out", 80_000L) {
                question == null && dao.pendingGeofencePrompt() == null
            }
            assertEquals(1, dao.listEvents().size)
            assertTrue(monitor != null)
            report("Reentry withdrew check-out after first departure: initial_latency_ms=$firstCheckoutLatency " +
                "display_on_at_prompt=$displayOnAtFirstCheckout")

            turnScreenOff()
            val (checkoutOffset, checkoutLatency) = leaveZone()
            val displayOnAtFinalCheckout = device.isScreenOn
            val checkoutPrompt = requireNotNull(dao.pendingGeofencePrompt())
            assertEquals("CHECK_OUT_PENDING", checkoutPrompt.transition)
            val usedAdaptive = dao.listGeofenceTransitionLogForBackup().any {
                it.placeUuid == checkoutPrompt.placeUuid && it.bucket == checkoutPrompt.bucket && it.transition == "EXIT_ADAPTIVE"
            }
            assertEquals(1, dao.listEvents().size)
            report("Check-out posted at simulated departure: latency_ms=$checkoutLatency adaptive=$usedAdaptive " +
                "display_on_at_prompt=$displayOnAtFinalCheckout")
            checkNotNull(question?.notification?.actions?.singleOrNull { it.title.toString() == "Yes" }).actionIntent.send()
            hold(checkoutOffset.toDouble(), "confirmed check-out", 20_000L) {
                dao.listEvents().size == 2 && question == null && monitor == null
            }
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), dao.listEvents().sortedBy { it.timestamp }.map { it.eventType })
        } finally {
            try {
                for (provider in providers.asReversed()) mockShell("cmd location providers remove-test-provider $provider")
            } finally {
                if (mockEnabled) mockShell("cmd appops set com.android.shell android:mock_location default")
                check(preferences.edit().putBoolean("quick_departure_enabled", false).commit())
                registrar.removeGeofences()
                if (screenWasOn && !device.isScreenOn) device.wakeUp()
            }
        }
        check("provider [mock]" !in mockShell("dumpsys location"))
        report("Original location providers restored")
    }

    @Test
    fun nativeCheckoutWorksWithQuickDepartureDisabled(): Unit = runBlocking {
        requireIsolatedPixel()
        check(InstrumentationRegistry.getArguments().getString("geofenceMockLocationAuthorized") == "true")
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val lockedAtStart = keyguard.isKeyguardLocked
        val origin = preciseLocation()
        val radiusM = 120.0
        val accuracyM = 8.0
        val direction = if (origin.latitude >= 89.99) -1 else 1
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        check(preferences.edit().putBoolean("enabled", true).putInt("dwell_minutes", 5)
            .putBoolean("quick_departure_enabled", false).commit())
        WorkManager.getInstance(context).cancelUniqueWork("places-restore-geofences").result.get(10, TimeUnit.SECONDS)
        dao.upsertPlace(PlaceEntity(uuid = FIXTURE, nickname = "Native Exit QA", lat = origin.latitude,
            lon = origin.longitude, radiusM = radiusM))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = FIXTURE))
        PlaceRepository(context).recordManualCheckIn(FIXTURE, System.currentTimeMillis() - 2_000L)
        assertEquals("CHECK_IN", dao.listEvents().single().eventType)
        assertNull(monitor)

        val registrar = PlaceGeofenceRegistrar(context, dao)
        val providers = mutableListOf<String>()
        val mockOp = mockShell("cmd appops get com.android.shell android:mock_location")
        check("No operations." in mockOp || "MOCK_LOCATION: default" in mockOp)
        check("provider [mock]" !in mockShell("dumpsys location"))
        var mockEnabled = false
        try {
            mockShell("cmd appops set com.android.shell android:mock_location allow")
            mockEnabled = true
            for (provider in listOf("gps", "network")) {
                mockShell("cmd location providers add-test-provider $provider")
                providers += provider
                mockShell("cmd location providers set-test-provider-enabled $provider true")
            }
            fun latitudeAt(offsetM: Double) = origin.latitude + direction * offsetM / 111_320.0
            fun fix(offsetM: Double): Long {
                val injectedAt = SystemClock.elapsedRealtime()
                for (provider in providers) {
                    mockShell("cmd location providers set-test-provider-location $provider --location ${latitudeAt(offsetM)},${origin.longitude} --accuracy $accuracyM")
                }
                return injectedAt
            }
            fix(0.0)
            assertEquals(PlaceGeofenceResult.Success, registrar.reconcile(refreshAnchor = true))
            repeat(8) {
                fix(0.0)
                delay(2_000L)
                assertNull(question)
                assertNull(monitor)
            }

            var firstConfidentOutsideAt: Long? = null
            for (offset in 0..240 step 20) {
                val offsetM = offset.toDouble()
                val injectedAt = fix(offsetM)
                val distance = GeoSearch.distanceMeters(origin.latitude, origin.longitude, latitudeAt(offsetM), origin.longitude)
                if (firstConfidentOutsideAt == null && distance > radiusM + accuracyM) firstConfidentOutsideAt = injectedAt
                delay(3_000L)
                if (question != null) break
            }
            try {
                withTimeout(150_000L) {
                    while (question == null) {
                        fix(240.0)
                        delay(2_000L)
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                val counts = dao.listGeofenceTransitionLogForBackup().groupingBy { it.transition }.eachCount()
                throw AssertionError("Native exit timed out: QA transitions=$counts", timeout)
            }
            val latency = SystemClock.elapsedRealtime() - checkNotNull(firstConfidentOutsideAt)
            val pending = checkNotNull(dao.pendingGeofencePrompt())
            val transitions = dao.listGeofenceTransitionLogForBackup()
            assertEquals("CHECK_OUT_PENDING", pending.transition)
            assertTrue(transitions.any { it.transition == "EXIT" && it.bucket == pending.bucket })
            assertTrue(transitions.none { it.transition == "EXIT_ADAPTIVE" })
            assertNull(monitor)
            assertEquals(1, dao.listEvents().size)
            assertEquals("Have you left Native Exit QA?",
                question?.notification?.extras?.getCharSequence("android.title")?.toString())
            report("Native-only checkout question: latency_ms=$latency display_on_at_prompt=${device.isScreenOn} locked_at_start=$lockedAtStart")
            checkNotNull(question?.notification?.actions?.singleOrNull { it.title.toString() == "Yes" }).actionIntent.send()
            await("confirmed native checkout") { dao.listEvents().size == 2 && question == null }
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), dao.listEvents().sortedBy { it.timestamp }.map { it.eventType })
            assertNull(monitor)
            if (lockedAtStart) assertTrue(keyguard.isKeyguardLocked)
        } finally {
            try {
                for (provider in providers.asReversed()) mockShell("cmd location providers remove-test-provider $provider")
            } finally {
                if (mockEnabled) mockShell("cmd appops set com.android.shell android:mock_location default")
                registrar.removeGeofences()
            }
        }
        check("provider [mock]" !in mockShell("dumpsys location"))
        report("Original location providers restored")
    }

    /** Leaves an open visit only in the disposable QA package for the host lifecycle test. */
    @Test
    fun seedOpenVisitForProcessRecovery(): Unit = runBlocking {
        requireIsolatedPixel()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        launchPlaces()
        val fix = preciseLocation()
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        check(preferences.edit().putBoolean("enabled", true).putBoolean("quick_departure_enabled", true).commit())
        dao.upsertPlace(PlaceEntity(uuid = FIXTURE, nickname = "Recovery QA", lat = fix.latitude,
            lon = fix.longitude, radiusM = 200.0))
        dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = FIXTURE))
        PlaceRepository(context).recordManualCheckIn(FIXTURE, System.currentTimeMillis() - 2_000L)
        assertEquals("CHECK_IN", dao.listEvents().single().eventType)
    }

    private fun launchPlaces() {
        launchPlacesShortcut()
        assertTrue("Places Home did not become visible", device.wait(Until.hasObject(By.text("Not checked in")), 20_000L))
    }

    private fun launchPlacesShortcut() {
        // am instrument restarts the QA process. Open its real Places entry point again.
        val launch = device.executeShellCommand(
            "am start -W -n ${context.packageName}/com.gernalix.personalhub.shortcut.PlacesShortcutActivity"
        )
        assertTrue("Places shortcut failed to launch", "Status: ok" in launch)
    }

    private suspend fun preciseLocation(): LocationSample = withTimeout(45_000L) {
        val location = FusedLocationCapsule(context)
        var sample = location.currentLocation()
        while (sample?.accuracyM?.let { it in 1.0..50.0 } != true) {
            delay(1_000L)
            sample = location.currentLocation()
        }
        checkNotNull(sample)
    }

    private suspend fun waitWithoutQuestion() {
        repeat(10) {
            assertNull(question)
            assertTrue(monitor != null)
            delay(2_000L)
        }
        Log.i(TAG, "Stationary inside for 20 s without a checkout question")
    }

    private suspend fun await(description: String, timeout: Long = 25_000L, condition: suspend () -> Boolean) {
        Log.i(TAG, "Waiting for $description")
        withTimeout(timeout) {
            while (!condition()) delay(250L)
        }
    }

    private fun report(message: String) {
        Log.i(TAG, message)
        instrumentation.sendStatus(2, Bundle().apply { putString("places_geofence_qa", message) })
    }

    private fun mockShell(command: String): String {
        val (stdout, stdin, stderr) = instrumentation.uiAutomation.executeShellCommandRwe(command)
        stdin.close()
        val output = ParcelFileDescriptor.AutoCloseInputStream(stdout).bufferedReader().use { it.readText() }
        val error = ParcelFileDescriptor.AutoCloseInputStream(stderr).bufferedReader().use { it.readText() }
        check(error.isBlank()) { "Mock-location command failed" }
        return output.trim()
    }

    private fun requireIsolatedPixel(requireReadyDatabase: Boolean = true) {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]+")))
        check(InstrumentationRegistry.getArguments().getString("geofencePixelAuthorized") == "true")
        check(Build.MANUFACTURER == "Google" && Build.MODEL == "Pixel 8a" && Build.DEVICE == "akita")
        check(device.executeShellCommand("getprop ro.kernel.qemu").trim() != "1")
        check(context.applicationContext is PersonalHubApplication)
        if (requireReadyDatabase) check(DatabaseStartupGate.status(context).ready)
        check(DatabaseProfiles.activeProfileId(context) == DatabaseProfiles.DEFAULT_PROFILE_ID)
        // Existing scenarios explicitly exercise the optional confirmation mode.
        check(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", false).commit())
    }

    private companion object {
        const val FIXTURE = "quick-departure-pixel-fixture"
        const val TAG = "PlacesGeofencePixel"
    }
}
