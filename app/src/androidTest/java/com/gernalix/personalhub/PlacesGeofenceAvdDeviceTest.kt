package com.gernalix.personalhub

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.room.withTransaction
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceRegistrar
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceResult
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceTransition
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceDao
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.hub.PlacesProfileRuntime
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlacesGeofenceAvdDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val question get() = notifications.activeNotifications.singleOrNull { it.tag == "places:geofence:question" }

    @Test fun defaultPlacesRegisterDeliverVisitsAndRenewCoverage() = runBlocking {
        requireIsolatedAvd()
        val database = PersonalHubDatabase.get(context)
        val dao = database.placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val repo = PlaceRepository(context)
        val home = legacyPlace("Casa QA", 36.0, 170.0)
        val legacyLibrary = legacyPlace("Biblioteca storica QA", 36.025, 130.0)
        val legacyArchive = legacyPlace("Archivio storico QA", 36.075, null)
        val optedOut = legacyPlace("Escluso QA", 36.19, 110.0)
        val legacy = listOf(home, legacyLibrary, legacyArchive)
        database.withTransaction {
            (legacy + optedOut).forEach { dao.upsertPlace(it) }
            dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = home.uuid, enabled = false))
        }
        repo.saveGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = optedOut.uuid, enabled = false))

        val priorMock = shell("cmd appops get com.android.shell android:mock_location")
        check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
        check(!shell("dumpsys location").contains("provider [mock]"))
        val providers = mutableListOf<String>()
        try {
            shell("cmd appops set com.android.shell android:mock_location allow")
            for (provider in listOf("gps", "network")) {
                shell("cmd location providers add-test-provider $provider")
                providers += provider
                shell("cmd location providers set-test-provider-enabled $provider true")
            }
            mockLocation(providers, OUTSIDE)
            assertTrue(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).putInt("dwell_minutes", 1).commit())
            val device = UiDevice.getInstance(instrumentation)
            assertTrue(device.pressHome())
            PlacesProfileRuntime.restoreActiveProfile(context)
            await("legacy fences restored by default", providers, OUTSIDE) {
                val dump = geofencer()
                legacy.all { registered(dump, it.uuid) } && !registered(dump, optedOut.uuid)
            }
            Log.i(TAG, "Defaults restored for legacy Casa, Biblioteca and Archivio; explicit opt-out excluded")

            val search = legacyPlace("Solo ricerca QA", 36.4, 75.0).copy(archived = true)
            val archive = legacyPlace("Archivio QA", 36.105, 75.0).copy(archived = true)
            database.withTransaction {
                dao.upsertPlace(search)
                dao.upsertPlace(archive)
            }
            val library = repo.savePlace(null, "Biblioteca QA", null, 36.04, -30.0, 210.0, null, "Luoghi")
            dao.restoreGeofenceDefaults(System.currentTimeMillis())
            assertNull(dao.geofenceConfig(archive.uuid))
            assertNull(dao.geofenceConfig(search.uuid))
            for (place in listOf(archive, search)) assertEquals(1, repo.archivePlace(place.uuid, archived = false))
            assertTrue(dao.listEvents().isEmpty())
            val ids = legacy.map { it.uuid } + listOf(library, archive.uuid, search.uuid)
            assertTrue(ids.all { dao.geofenceConfig(it)?.enabled == true })
            await("all six fences registered after restoring saved places", providers, OUTSIDE) {
                val dump = geofencer()
                ids.all { registered(dump, it) } && !registered(dump, optedOut.uuid)
            }
            Log.i(TAG, "Registered: Casa QA=${home.uuid} Biblioteca storica QA=${legacyLibrary.uuid} Archivio storico QA=${legacyArchive.uuid} Biblioteca QA=$library Archivio QA=${archive.uuid} Solo ricerca QA=${search.uuid}")
            repo.savePlace(library, "Biblioteca QA", null, 36.05, -30.0, 310.0, null, null)
            await("edited coordinates and radius read back from Google Play Services", providers, OUTSIDE) {
                geofencer().lineSequence().any { "id:$library " in it && "36.050000" in it && "310m" in it }
            }
            Log.i(TAG, "Refresh after edit confirmed for Biblioteca QA")

            assertTrue(dao.listEvents().none { it.placeId == search.uuid })
            verifyOverlap(dao, repo, home.uuid, library, providers)
            verifyCoverageRenewal(database, search, providers)
        } finally {
            try {
                for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
            } finally {
                shell("cmd appops set com.android.shell android:mock_location default")
            }
        }
        check(!shell("dumpsys location").contains("provider [mock]"))
    }

    @Test fun distantArrivalSurvivesMissingPriorExit() = runBlocking {
        requireIsolatedAvd()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val previous = legacyPlace("Previous QA", 36.0, 100.0)
        val destination = legacyPlace("Destination QA", 36.4, 100.0)
        dao.upsertPlace(previous)
        dao.upsertPlace(destination)
        val priorMock = shell("cmd appops get com.android.shell android:mock_location")
        check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
        check(!shell("dumpsys location").contains("provider [mock]"))
        val providers = mutableListOf<String>()
        try {
            shell("cmd appops set com.android.shell android:mock_location allow")
            for (provider in listOf("gps", "network")) {
                shell("cmd location providers add-test-provider $provider")
                providers += provider
                shell("cmd location providers set-test-provider-enabled $provider true")
            }
            // Start already far from the old visit: the platform has no old EXIT to deliver.
            mockLocation(providers, OUTSIDE)
            assertTrue(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).putInt("dwell_minutes", 1).commit())
            PlaceRepository(context).recordManualCheckIn(previous.uuid, System.currentTimeMillis() - 120_000L)
            assertTrue(UiDevice.getInstance(instrumentation).pressHome())
            assertEquals("Platform registration result", PlaceGeofenceResult.Success,
                PlaceGeofenceRegistrar(context, dao).reconcile(refreshAnchor = true))
            await("both distant places registered", providers, OUTSIDE) {
                registered(geofencer(), previous.uuid) && registered(geofencer(), destination.uuid)
            }
            await("real destination DWELL and recovery question", providers, 36.4) {
                signalExists(dao, destination.uuid, "DWELL") &&
                    dao.pendingGeofencePrompt()?.transition == "SWITCH_PENDING" && title() == "Are you at Destination QA?"
            }
            assertTrue(!signalExists(dao, previous.uuid, "EXIT"))
            assertEquals(1, dao.listEvents().size)
            assertTrue(question?.notification?.extras?.getCharSequence("android.text").toString().contains("departure time is unknown"))
            confirmQuestion()
            await("explicit switch confirmed", providers, 36.4) {
                dao.listEvents().size == 3 && dao.pendingGeofencePrompt() == null && question == null
            }
            val events = dao.listEvents()
            val checkout = events.single { it.placeId == previous.uuid && it.eventType == "CHECK_OUT" }
            assertTrue(checkout.notes.orEmpty().contains("Departure time unknown"))
            assertEquals(checkout.timestamp, events.single { it.placeId == destination.uuid }.timestamp)
            assertTrue(signalExists(dao, destination.uuid, "CONFIRMED_SWITCH"))
            Log.i(TAG, "Distant arrival recovered without a platform EXIT; no visit change before explicit confirmation")
        } finally {
            try {
                for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
            } finally {
                shell("cmd appops set com.android.shell android:mock_location default")
            }
        }
        check(!shell("dumpsys location").contains("provider [mock]"))
    }

    /** Android Room + notification action test; the DWELL is injected, not a Play Services event. */
    @Test fun recoveredArrivalReceiverOnAndroid(): Unit = runBlocking {
        requireIsolatedAvd()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val previous = legacyPlace("Previous QA", 36.0, 100.0)
        val destination = legacyPlace("Destination QA", 36.4, 100.0)
        dao.upsertPlace(previous)
        dao.upsertPlace(destination)
        dao.restoreGeofenceDefaults(System.currentTimeMillis())
        assertTrue(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true).putInt("dwell_minutes", 1).commit())
        PlaceRepository(context).recordManualCheckIn(previous.uuid, System.currentTimeMillis() - 120_000L)
        val at = System.currentTimeMillis()
        assertTrue(UiDevice.getInstance(instrumentation).pressHome())
        val result = PlaceGeofenceReceiver.handleTransitions(context, listOf(destination.uuid),
            PlaceGeofenceTransition.DWELL, at, LocationSample(36.4, -30.0, 5.0, at))
        assertEquals(PlaceGeofenceResult.Success, result[destination.uuid])
        assertEquals("SWITCH_PENDING", dao.pendingGeofencePrompt()?.transition)
        assertEquals(1, dao.listEvents().size)
        assertEquals("Are you at Destination QA?", title())
        confirmQuestion()
        repeat(40) {
            if (dao.pendingGeofencePrompt() == null) return@repeat
            delay(100)
        }
        val events = dao.listEvents()
        assertEquals(3, events.size)
        assertEquals(at, events.single { it.eventType == "CHECK_OUT" }.timestamp)
        assertEquals(at, events.single { it.placeId == destination.uuid }.timestamp)
        assertTrue(events.single { it.eventType == "CHECK_OUT" }.notes.orEmpty().contains("Departure time unknown"))
        assertTrue(signalExists(dao, destination.uuid, "CONFIRMED_SWITCH"))
        assertNull(dao.pendingGeofencePrompt())
        Log.i(TAG, "Injected DWELL on Android: real notification confirmation committed both visits atomically")
    }

    /** Real Play Services failure and recovery through the existing unique WorkManager request. */
    @Test fun registrationHealthAndAutomaticRetry(): Unit = runBlocking {
        requireIsolatedAvd()
        val dao = PersonalHubDatabase.get(context).placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val device = UiDevice.getInstance(instrumentation)
        val manager = WorkManager.getInstance(context)
        val health = context.getSharedPreferences("places_geofence_registration_health", Context.MODE_PRIVATE)
        val originalAccuracy = setLocationAccuracy(device, false)
        try {
            assertTrue(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).putInt("dwell_minutes", 1).commit())
            val destination = legacyPlace("Retry destination QA", 36.4, 100.0)
            dao.upsertPlace(destination)
            val result = PlaceGeofenceRegistrar(context, dao).reconcile(refreshAnchor = true)
            assertEquals(PlaceGeofenceResult.RegistrationFailed, result)
            assertEquals("FAILED", health.getString("state", null))
            assertEquals(1000, health.getInt("error_code", -1))
            assertEquals(1, health.getInt("eligible", -1))
            assertTrue(!health.contains("monitored"))
            val workId = withTimeout(15_000) {
                while (true) {
                    val live = manager.getWorkInfosForUniqueWork("places-restore-geofences").get(5, TimeUnit.SECONDS)
                        .filter { !it.state.isFinished }
                    if (live.isNotEmpty()) {
                        assertEquals(1, live.size)
                        return@withTimeout live.single().id
                    }
                    delay(200)
                }
                error("No recovery request")
            }
            Log.i(TAG, "Platform error 1000 persisted; one existing recovery work request enqueued")
            setLocationAccuracy(device, true)
            // Establish the outside fix before the queued recovery can install a
            // fence. A provider created only after recovery has no outside history.
            val priorMock = shell("cmd appops get com.android.shell android:mock_location")
            check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
            check(!shell("dumpsys location").contains("provider [mock]"))
            val providers = mutableListOf<String>()
            try {
                shell("cmd appops set com.android.shell android:mock_location allow")
                for (provider in listOf("gps", "network")) {
                    shell("cmd location providers add-test-provider $provider")
                    providers += provider
                    shell("cmd location providers set-test-provider-enabled $provider true")
                }
                // Only the already enqueued WorkManager request can restore coverage.
                withTimeout(240_000) {
                    while (true) {
                        mockLocation(providers, OUTSIDE)
                        if (manager.getWorkInfoById(workId).get(5, TimeUnit.SECONDS)?.state == WorkInfo.State.SUCCEEDED) break
                        delay(2_000)
                    }
                }
                assertEquals("REGISTERED", health.getString("state", null))
                assertEquals(1, health.getInt("monitored", -1))
                assertEquals(1, health.getInt("eligible", -1))
                assertTrue(!health.contains("error_code"))
                // Some Play images redact the circle identifier. Require both the
                // configured delay and real delivery for the exact new place.
                // WorkManager can finish before Play services publishes the new
                // circle in its dump. Keep sending outside fixes until it appears.
                var observations = 0
                await("the one-minute fence after retry", providers, OUTSIDE) {
                    observations++
                    val dump = geofencer()
                    registered(dump, destination.uuid) || dump.lineSequence().any { "dwell=60000ms" in it }
                }
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putInt("qa_retry_fence_observations", observations)
                })
                repeat(4) { mockLocation(providers, OUTSIDE); delay(2_000) }
                assertFalse(signalExists(dao, destination.uuid, "ENTER"))
                assertFalse(signalExists(dao, destination.uuid, "DWELL"))
                assertNull(question)
                val wall = System.currentTimeMillis()
                val start = android.os.SystemClock.elapsedRealtime()
                await("retry destination ENTER", providers, 36.4) {
                    signalExists(dao, destination.uuid, "ENTER")
                }
                await("retry destination DWELL", providers, 36.4) {
                    signalExists(dao, destination.uuid, "DWELL") && title() == "Are you at Retry destination QA?"
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                val wallDuration = System.currentTimeMillis() - wall
                val prompt = requireNotNull(dao.pendingGeofencePrompt())
                assertEquals(destination.uuid, prompt.placeUuid)
                // The diagnostic journal is written just after the notification.
                suspend fun signals() = com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess.read(
                    context, DatabaseProfiles.activeProfileId(context), "transition",
                    0L, Long.MAX_VALUE, destination.uuid, null, 50).getJSONArray("rows").let { rows ->
                    (0 until rows.length()).map { rows.getJSONObject(it) }.filter {
                        it.optString("place_uuid") == destination.uuid && it.optString("source") == "NATIVE"
                    }
                }
                val native = withTimeout(10_000L) {
                    var records = signals()
                    while (records.none { it.optString("transition") == "DWELL" }) {
                        delay(100L)
                        records = signals()
                    }
                    records
                }
                fun sinceStart(kind: String, field: String) = native.filter { it.optString("transition") == kind }
                    .minOf { it.getLong(field) - wall }
                val entry = sinceStart("ENTER", "detected_at_ms")
                val promptDelay = prompt.createdAt - wall - entry
                val durations = listOf(elapsed, wallDuration, entry, sinceStart("ENTER", "received_at_ms"),
                    sinceStart("DWELL", "detected_at_ms"), sinceStart("DWELL", "received_at_ms"), promptDelay)
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("qa_retry_dwell_ms", durations.joinToString(","))
                })
                assertTrue("retry-dwell-early-ms=$promptDelay", promptDelay >= 60_000L)
                assertTrue("retry-dwell-early-ms=$elapsed", elapsed >= 55_000L)
            } finally {
                try {
                    for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
                } finally {
                    shell("cmd appops set com.android.shell android:mock_location default")
                }
            }
            assertTrue(dao.listEvents().isEmpty())
            Log.i(TAG, "Existing WorkManager request recovered after Location Accuracy returned; 1/1 registered, error cleared")
        } finally {
            setLocationAccuracy(device, originalAccuracy)
        }
    }

    private fun setLocationAccuracy(device: UiDevice, enabled: Boolean): Boolean {
        // The Google APIs image exposes no Play Store accuracy preferences.
        // Leave the provider in its original state on this image. Every route
        // still checks registration, transitions and notification readback.
        if (InstrumentationRegistry.getArguments().getString("useImageLocationSettings") == "true") {
            require(enabled && context.packageName in setOf(
                "com.gernalix.personalhub.qa83", "com.gernalix.personalhub.qa10944"))
            require(shell("cmd location is-location-enabled").trim() == "true")
            return true
        }
        shell("am start -a com.google.android.gms.location.settings.GOOGLE_LOCATION_SETTINGS")
        requireNotNull(device.wait(Until.findObject(By.text("Location services")), 15_000)).click()
        requireNotNull(device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)(Google )?Location Accuracy"))), 10_000)).click()
        val selector = By.res("android", "switch_widget")
        val original = requireNotNull(device.wait(Until.findObject(selector), 10_000)).isChecked
        if (original != enabled) {
            requireNotNull(device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)Improve Location Accuracy"))), 10_000)).click()
            assertTrue(device.wait(Until.hasObject(By.res("android", "switch_widget").checked(enabled)), 10_000))
        }
        assertTrue(device.pressHome())
        return original
    }

    /** Screen-off adaptive exit with real fused location updates and no native EXIT available. */
    @Test fun adaptiveDepartureWithScreenOffAndNoPlatformExit(): Unit = runBlocking {
        requireIsolatedAvd()
        val database = PersonalHubDatabase.get(context)
        val dao = database.placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val device = UiDevice.getInstance(instrumentation)
        val latitude = 55.687
        val longitude = 12.535
        val place = PlaceEntity(uuid = "quick-departure-fixture", nickname = "Departure QA", lat = latitude, lon = longitude, radiusM = 75.0)
        val preferences = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        val originalAccuracy = setLocationAccuracy(device, true)
        val providers = mutableListOf<String>()
        val priorMock = shell("cmd appops get com.android.shell android:mock_location")
        check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
        check(!shell("dumpsys location").contains("provider [mock]"))
        fun fix(lon: Double) {
            for (provider in providers) shell("cmd location providers set-test-provider-location $provider --location $latitude,$lon --accuracy 5")
        }
        fun monitoring() = notifications.activeNotifications.any { it.id == 43192 && it.notification.channelId == "places_departure_monitor" }
        suspend fun hold(lon: Double, timeout: Long, ready: suspend () -> Boolean) {
            withTimeout(timeout) {
                while (!ready()) { fix(lon); delay(1_000L) }
            }
        }
        try {
            shell("cmd appops set com.android.shell android:mock_location allow")
            for (provider in listOf("gps", "network")) {
                shell("cmd location providers add-test-provider $provider")
                providers += provider
                shell("cmd location providers set-test-provider-enabled $provider true")
            }
            check(preferences.edit().putBoolean("enabled", true).putBoolean("quick_departure_enabled", true).commit())
            fix(longitude)
            PlaceGeofenceRegistrar(context, dao).removeGeofences()
            dao.upsertPlace(place)
            dao.restoreGeofenceDefaults(System.currentTimeMillis())
            shell("am start -W -n ${context.packageName}/com.gernalix.personalhub.shortcut.PlacesShortcutActivity")
            assertTrue(device.wait(Until.hasObject(By.text("Not checked in")), 15_000))
            assertTrue(!monitoring())
            PlaceRepository(context).recordManualCheckIn(place.uuid, System.currentTimeMillis() - 2_000L)
            hold(longitude, 40_000L) { monitoring() && shell("logcat -d -s PlaceDeparture:I").contains("Balanced location updates active") }
            // Startup may still be restoring the native fence. First establish the
            // normal registration, then remove only this isolated QA app's fences.
            hold(longitude, 30_000L) { geofencer().contains("id:${place.uuid} ") }
            WorkManager.getInstance(context).cancelUniqueWork("places-restore-geofences").result.get(10, TimeUnit.SECONDS)
            // Simulate the platform losing this fence while PH still believes it
            // registered. The owner's remove-all API also clears registration state,
            // which would correctly cause an immediate re-registration on the next fix.
            val client = com.google.android.gms.location.LocationServices.getGeofencingClient(context)
            com.google.android.gms.tasks.Tasks.await(client.removeGeofences(listOf(place.uuid)), 20, TimeUnit.SECONDS)
            assertTrue(!geofencer().contains("id:${place.uuid} "))
            repeat(10) { fix(longitude); delay(2_000L); assertNull(question); assertTrue(!geofencer().contains("id:${place.uuid} ")) }
            Log.i(TAG, "QUICK stationary inside: foreground notification present; no checkout question")
            assertTrue(device.pressHome())
            if (device.isScreenOn) device.sleep()
            assertTrue(!device.isScreenOn)
            val departure = android.os.SystemClock.elapsedRealtime()
            // Approx 250 m east of a 75 m radius. No platform fence is registered for the fixture.
            hold(longitude + 0.004, 65_000L) {
                title() == "Have you left ${place.nickname}?" && signalExists(dao, place.uuid, "EXIT_ADAPTIVE")
            }
            val latency = android.os.SystemClock.elapsedRealtime() - departure
            assertTrue(!device.isScreenOn)
            assertTrue(!geofencer().contains("id:${place.uuid} "))
            assertEquals(1, dao.listEvents().size)
            Log.i(TAG, "QUICK screen-off checkout notification latency_ms=$latency; adaptive evidence; no native fence; no automatic visit mutation")
            confirmQuestion()
            hold(longitude + 0.004, 20_000L) { dao.listEvents().size == 2 && question == null && !monitoring() }
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), dao.listEvents().sortedBy { it.timestamp }.map { it.eventType })
            // The common receiver writes EXIT for *both* sources, then marks an
            // adaptive exit with the same detection time. Prove provenance using
            // the owner's journal as well as the actual platform fence inventory.
            val logs = dao.listGeofenceTransitionLogForBackup().filter { it.placeUuid == place.uuid }
            val adaptive = logs.single { it.transition == "EXIT_ADAPTIVE" }
            assertEquals(adaptive.bucket, logs.single { it.transition == "EXIT" }.bucket)
            val page = com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess.read(
                context, DatabaseProfiles.activeProfileId(context), "transition",
                0L, Long.MAX_VALUE, place.uuid, null, 50)
            assertTrue("Unexpectedly truncated departure journal", page.isNull("next_before"))
            val rows = page.getJSONArray("rows")
            val exits = (0 until rows.length()).map { rows.getJSONObject(it) }.filter {
                it.optString("place_uuid") == place.uuid && it.optString("transition") == "EXIT"
            }
            assertTrue("A platform EXIT was delivered", exits.none { it.optString("source") == "NATIVE" })
            assertEquals("ADAPTIVE", exits.single().getString("source"))
            assertEquals(-adaptive.bucket, exits.single().getLong("detected_at_ms"))
            Log.i(TAG, "QUICK confirmation recorded once; foreground monitoring stopped")
        } finally {
            try {
                check(preferences.edit().putBoolean("quick_departure_enabled", false).commit())
                context.stopService(android.content.Intent().setClassName(context.packageName,
                    "com.gernalix.luoghi.capsules.geofence.ActiveDepartureService"))
                for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
            } finally {
                shell("cmd appops set com.android.shell android:mock_location default")
                if (!device.isScreenOn) device.wakeUp()
                if (!originalAccuracy) setLocationAccuracy(device, false)
            }
        }
        check(!shell("dumpsys location").contains("provider [mock]"))
    }

    /** Urban synthetic route, real five-minute dwell, genuine Google Play Services broadcasts. */
    @Test fun copenhagenRouteWith377EligiblePlaces(): Unit = runBlocking {
        requireIsolatedAvd()
        val database = PersonalHubDatabase.get(context)
        val dao = database.placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        val device = UiDevice.getInstance(instrumentation)
        val latitude = 55.687
        val aLon = 12.535
        val bLon = 12.585
        val outsideLon = aLon - 0.0035
        val a = PlaceEntity(uuid = "route-a", nickname = "Copenhagen A QA", lat = latitude, lon = aLon, radiusM = 40.0, sourceApp = "Luoghi")
        val b = PlaceEntity(uuid = "route-b", nickname = "Copenhagen B QA", lat = latitude, lon = bLon, radiusM = 75.0, sourceApp = "Google Maps")
        val decoys = List(375) { index ->
            val group = index / 125
            val j = index % 125
            val center = when (group) { 0 -> aLon; 1 -> bLon; else -> (aLon + bLon) / 2 }
            // Off-corridor rows prevent a stationary fixture from being mistaken for A or B.
            val latOffset = if (group == 2) 0.012 + (j / 25) * 0.001 else 0.0025 + (j / 25) * 0.001
            PlaceEntity(uuid = "route-other-$index", nickname = "Synthetic urban place $index",
                lat = latitude + if (j % 2 == 0) latOffset else -latOffset,
                lon = center + (j % 25 - 12) * 0.0008,
                radiusM = if (index % 7 == 0) 25.0 else null,
                sourceApp = if (index % 3 == 0) "Google Timeline" else if (index % 3 == 1) "Google Maps" else "Luoghi")
        }
        val missing = List(4) { PlaceEntity(uuid = "route-missing-$it", nickname = "No coordinates $it") }
        val fixtures = listOf(a,b) + decoys + missing
        database.withTransaction { fixtures.forEach { dao.upsertPlace(it) } }
        assertEquals(381, dao.listAllPlacesForBackup().size)
        val priorMock = shell("cmd appops get com.android.shell android:mock_location")
        check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
        check(!shell("dumpsys location").contains("provider [mock]"))
        val providers = mutableListOf<String>()
        val started = android.os.SystemClock.elapsedRealtime()
        fun elapsed() = (android.os.SystemClock.elapsedRealtime() - started) / 1000
        fun trace(message: String) = Log.i(TAG, "URBAN t=${elapsed()}s $message")
        fun fix(lon: Double) {
            for (provider in providers) shell("cmd location providers set-test-provider-location $provider --location $latitude,$lon --accuracy 5")
        }
        fun fenceLines() = geofencer().lineSequence().filter { "Geofence[CIRCLE id:" in it && context.packageName in it }.toList()
        fun ids(lines: List<String>) = lines.map { it.substringAfter("Geofence[CIRCLE id:").substringBefore(' ') }.toSet()
        fun macro(lines: List<String>) = lines.firstOrNull { "id:places-coverage-boundary " in it }?.substringAfter("id:places-coverage-boundary ")?.substringBefore(", resp=") ?: "absent"
        suspend fun journal(id: String) = dao.listGeofenceTransitionLogForBackup().filter { it.placeUuid == id }.map { it.transition }
        suspend fun hold(lon: Double, description: String, timeoutSeconds: Int, ready: suspend () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + timeoutSeconds * 1000L
            var lastLog = -30L
            val beginning = elapsed()
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                fix(lon)
                if (ready()) return
                if (elapsed() - beginning - lastLog >= 30) {
                    lastLog = elapsed() - beginning
                    trace("$description elapsed=${lastLog}s A=${journal(a.uuid)} B=${journal(b.uuid)} question=${title()}")
                }
                delay(5_000)
            }
            error("Timeout: $description; A=${journal(a.uuid)} B=${journal(b.uuid)}; question=${title()}; registered=${ids(fenceLines()).size}")
        }
        val originalAccuracy = setLocationAccuracy(device, true)
        try {
            shell("cmd appops set com.android.shell android:mock_location allow")
            for (provider in listOf("gps", "network")) {
                shell("cmd location providers add-test-provider $provider")
                providers += provider
                shell("cmd location providers set-test-provider-enabled $provider true")
            }
            assertTrue(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).putInt("dwell_minutes", 5).commit())
            fix(outsideLon)
            repeat(3) { delay(3_000); fix(outsideLon) }
            assertTrue(device.pressHome())
            val initial = PlaceGeofenceRegistrar(context, dao).reconcile(refreshAnchor = true)
            trace("Initial registration returned $initial; 381 saved, 377 coordinates, 5 minute dwell")
            hold(outsideLon, "Initial coverage", 120) {
                val lines = fenceLines(); val current = ids(lines)
                current.size == 100 && a.uuid in current && b.uuid !in current && "places-coverage-boundary" in current &&
                    lines.any { "id:${a.uuid} " in it && "dwell=300000ms" in it }
            }
            val initialLines = fenceLines(); val initialIds = ids(initialLines)
            val health = context.getSharedPreferences("places_geofence_registration_health", Context.MODE_PRIVATE)
            assertEquals(377, health.getInt("eligible", -1))
            assertEquals(99, health.getInt("monitored", -1))
            trace("START 99/377 plus macro; A registered, B omitted; macro=${macro(initialLines)}")
            assertNull(question)
            val arrivedA = elapsed()
            hold(aLon, "Hold A", 480) {
                title() == "Are you at ${a.nickname}?" && signalExists(dao, a.uuid, "DWELL")
            }
            val dwellA = elapsed() - arrivedA
            assertTrue("A prompted before 5 minute stay: $dwellA", dwellA >= 295)
            assertEquals(listOf<String>(), geofenceEvents(dao, a.uuid))
            trace("A notification after ${dwellA}s; journal=${journal(a.uuid)}; no visit before answer")
            confirmQuestion()
            hold(aLon, "Confirm A", 20) { geofenceEvents(dao, a.uuid) == listOf("CHECK_IN") && question == null }
            trace("A check-in confirmed; screen will be off during travel and B stay")
            if (device.isScreenOn) device.sleep()
            assertTrue(!device.isScreenOn)
            var exitConfirmed = false
            var bFirstStep: Int? = null
            var bFirstSeconds: Long? = null
            var maximumChurn = 0
            var sawMoreThan100 = false
            var screenOnDuringTravel = false
            suspend fun maybeCheckoutA() {
                val p = dao.pendingGeofencePrompt()
                if (!exitConfirmed && p?.placeUuid == a.uuid && p.transition == "CHECK_OUT_PENDING" && question != null) {
                    trace("A EXIT notification while moving; journal=${journal(a.uuid)}")
                    confirmQuestion()
                    exitConfirmed = true
                }
            }
            val departure = elapsed()
            for (step in 1..30) {
                val lon = aLon + (bLon - aLon) * step / 30.0
                fix(lon)
                delay(7_000)
                maybeCheckoutA()
                val lines = fenceLines(); val current = ids(lines)
                sawMoreThan100 = sawMoreThan100 || current.size > 100
                maximumChurn = maxOf(maximumChurn, (initialIds - current).size)
                screenOnDuringTravel = screenOnDuringTravel || device.isScreenOn
                if (b.uuid in current && bFirstStep == null) {
                    bFirstStep = step; bFirstSeconds = elapsed() - departure
                    trace("B first registered step=$step/30 longitude=$lon before_arrival=${step < 30}")
                }
                trace("MOVE step=$step/30 lon=$lon slots=${current.size} changed_from_start=${(initialIds-current).size} B_registered=${b.uuid in current} macro=${macro(lines)} screen_on=${device.isScreenOn} A=${journal(a.uuid)}")
            }
            val arrivedB = elapsed() - 7
            trace("ARRIVAL B; travel=${elapsed()-departure}s A_checkout_answered=$exitConfirmed B_first_step=$bFirstStep slot_churn=$maximumChurn screen_on_during_travel=$screenOnDuringTravel")
            hold(bLon, "Hold B", 480) {
                maybeCheckoutA()
                val p = dao.pendingGeofencePrompt()
                p?.placeUuid == b.uuid && question != null && signalExists(dao, b.uuid, "DWELL")
            }
            val dwellB = elapsed() - arrivedB
            val arrivalKind = requireNotNull(dao.pendingGeofencePrompt()).transition
            trace("B notification after ${dwellB}s; kind=$arrivalKind journal=${journal(b.uuid)} screen_on=${device.isScreenOn}")
            assertTrue("B prompted before 5 minute stay: $dwellB", dwellB >= 295)
            assertTrue(geofenceEvents(dao, b.uuid).isEmpty())
            assertTrue(arrivalKind == "CHECK_IN_PENDING" || arrivalKind == "SWITCH_PENDING")
            confirmQuestion()
            hold(bLon, "Confirm B", 20) { geofenceEvents(dao, b.uuid) == listOf("CHECK_IN") && question == null }
            val events = dao.listEvents().sortedBy { it.timestamp }
            trace("FINAL events=${events.map { it.placeId + ":" + it.eventType }} A=${journal(a.uuid)} B=${journal(b.uuid)}; A_exit_answered=$exitConfirmed B_first_step=$bFirstStep max_slot_churn=$maximumChurn screen_on_during_travel=$screenOnDuringTravel")
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), geofenceEvents(dao,a.uuid))
            assertEquals(listOf("CHECK_IN"), geofenceEvents(dao,b.uuid))
            assertEquals(3, events.size)
            assertTrue("No dynamic coverage change", maximumChurn > 0)
            assertTrue("More than 100 geofences observed", !sawMoreThan100)
            assertTrue("B did not become registered before reaching its radius", (bFirstStep ?: 30) < 30)
            assertTrue("A EXIT or checkout notification was missed", exitConfirmed && signalExists(dao,a.uuid,"EXIT"))
            assertEquals("CHECK_IN_PENDING", arrivalKind)
            assertTrue("Screen unexpectedly on during travel", !screenOnDuringTravel)
            trace("PASS: full A -> B route; B registration ${bFirstSeconds}s after departure; dwell A=${dwellA}s B=${dwellB}s; 3 confirmed events, no false visits")
        } finally {
            try {
                for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
            } finally {
                shell("cmd appops set com.android.shell android:mock_location default")
                if (!device.isScreenOn) device.wakeUp()
                if (!originalAccuracy) setLocationAccuracy(device, false)
            }
        }
        check(!shell("dumpsys location").contains("provider [mock]"))
    }

    /**
     * Explicitly authorized real Places snapshot projection. The fixture is provisioned
     * only into a new isolated QA package, never included in the repository or APK.
     * No direct transition injection and no test-time clock acceleration.
     */
    @Test fun realPlacesSnapshotRouteWithDiagnostics(): Unit = runBlocking {
        requireIsolatedAvd()
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "com.gernalix.personalhub.qa10944")
        check(args.getString("geofenceRealPlacesAuthorized") == "true")
        val fixture = java.io.File(context.filesDir, "qa-real-places-fixture.json")
        check(fixture.isFile && fixture.length() in 1..2_000_000L)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(fixture.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(digest == args.getString("fixtureSha256"))
        val source = org.json.JSONObject(fixture.readText())
        val scenario = source.getJSONObject("scenario")
        check(scenario.getInt("source_schema") == PersonalHubDatabase.SCHEMA_VERSION)
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        check(dao.listAllPlacesForBackup().isEmpty() && dao.listEvents().isEmpty())
        fun org.json.JSONObject.stringOrNull(key: String) = if (isNull(key)) null else getString(key)
        fun org.json.JSONObject.doubleOrNull(key: String) = if (isNull(key)) null else getDouble(key)
        fun org.json.JSONObject.longOrNull(key: String) = if (isNull(key)) null else getLong(key)
        fun org.json.JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
        val places = source.getJSONArray("places").objects().map {
            PlaceEntity(uuid = it.getString("uuid"), nickname = it.getString("nickname"),
                lat = it.doubleOrNull("lat"), lon = it.doubleOrNull("lon"), radiusM = it.doubleOrNull("radius_m"),
                sourceApp = it.stringOrNull("source_app"), createdAt = it.getLong("created_at"),
                updatedAt = it.getLong("updated_at"), archived = it.getInt("archived") != 0,
                firstCheckInAtPlace = it.longOrNull("first_check_in_at_place"))
        }
        check(places.size == scenario.getInt("place_count"))
        val configs = source.getJSONArray("configs").objects()
        val optouts = source.getJSONArray("optouts").objects()
        check(configs.size == scenario.getInt("config_count") && optouts.size == scenario.getInt("optout_count"))
        val a = places.single { it.uuid == scenario.getString("a_id") }
        val b = places.single { it.uuid == scenario.getString("b_id") }
        val aLat = requireNotNull(a.lat); val aLon = requireNotNull(a.lon)
        val bLat = requireNotNull(b.lat); val bLon = requireNotNull(b.lon)
        val distance = scenario.getDouble("distance_m")
        val speed = scenario.getDouble("speed_mps")
        val aRadius = com.gernalix.luoghi.capsules.checkin.CheckInPolicy.effectiveRadiusM(a)
        val bRadius = com.gernalix.luoghi.capsules.checkin.CheckInPolicy.effectiveRadiusM(b)
        check(distance in 600.0..2500.0 && speed == 10.0 && scenario.getInt("dwell_minutes") == 5)
        val profile = DatabaseProfiles.activeProfileId(context)
        val device = UiDevice.getInstance(instrumentation)
        val providers = mutableListOf<String>()
        val clock = android.os.SystemClock::elapsedRealtime
        val started = clock()
        val startedWall = System.currentTimeMillis()
        val prefs = context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE)
        val result = org.json.JSONObject().put("scenario", scenario).put("fixture_sha256", digest)
        val observations = org.json.JSONArray()
        result.put("observations", observations)
        var accuracyBefore: Boolean? = null
        var sawB = false
        var bRegistrationMs: Long? = null
        var firstOutsideA: Long? = null
        var firstPossiblyInsideB: Long? = null
        var checkoutAsked: Long? = null
        var checkoutAnswered = false
        var arrivalAsked: Long? = null
        var arrivalType: String? = null
        var unexpectedPrompt = false
        var maxSlots = 0
        fun trace(message: String) {
            val elapsed = clock() - started
            Log.i(TAG, "REAL_ROUTE t_ms=$elapsed $message")
            observations.put(org.json.JSONObject().put("elapsed_ms", elapsed).put("message", message))
        }
        fun fix(fraction: Double) {
            val lat = aLat + (bLat - aLat) * fraction
            val lon = aLon + (bLon - aLon) * fraction
            for (provider in providers) shell("cmd location providers set-test-provider-location $provider --location $lat,$lon --accuracy 5")
            if (fraction * distance > aRadius + 5.0 && firstOutsideA == null) firstOutsideA = clock()
            if ((1.0 - fraction) * distance <= bRadius + 5.0 && firstPossiblyInsideB == null) firstPossiblyInsideB = clock()
        }
        fun platformIds(): Set<String> = geofencer().lineSequence()
            .filter { "Geofence[CIRCLE id:" in it && context.packageName in it }
            .map { it.substringAfter("Geofence[CIRCLE id:").substringBefore(' ') }.toSet()
        suspend fun page(kind: String, query: String? = null) =
            com.gernalix.luoghi.hub.GeofenceDiagnosticsAccess.read(context, profile, kind,
                startedWall, Long.MAX_VALUE, query, null, 25).getJSONArray("rows").objects()
        suspend fun observeCoverage(label: String) {
            val ids = platformIds()
            maxSlots = maxOf(maxSlots, ids.size)
            if (b.uuid in ids && !sawB) { sawB = true; bRegistrationMs = clock() - started }
            val row = page("coverage").firstOrNull()
            val ack = row?.optBoolean("acknowledged") == true
            val journalIds = row?.optJSONArray("selected")?.objects()?.map { it.getString("place_uuid") }?.toMutableSet()
            if (row?.optJSONObject("technical_fence") != null) journalIds?.add("places-coverage-boundary")
            val matches = ack && journalIds == ids
            observations.put(org.json.JSONObject().put("elapsed_ms", clock() - started).put("phase", label)
                .put("platform_slots", ids.size).put("platform_a", a.uuid in ids).put("platform_b", b.uuid in ids)
                .put("journal_ack", ack).put("journal_matches_platform", matches).put("screen_on", device.isScreenOn)
                .put("journal_state", row?.optString("state") ?: "NONE"))
            trace("$label slots=${ids.size} A_registered=${a.uuid in ids} B_registered=${b.uuid in ids} ack=$ack match=$matches")
        }
        suspend fun inspectQuestion() {
            val pending = dao.pendingGeofencePrompt() ?: return
            if (question == null) return
            when {
                pending.placeUuid == a.uuid && pending.transition == "CHECK_OUT_PENDING" && !checkoutAnswered -> {
                    checkoutAsked = clock()
                    trace("A checkout question observed; confirmed via real Yes PendingIntent")
                    confirmQuestion()
                    checkoutAnswered = true
                }
                pending.placeUuid == b.uuid && pending.transition in setOf("CHECK_IN_PENDING", "SWITCH_PENDING") -> {
                    if (arrivalAsked == null) {
                        arrivalAsked = clock()
                        arrivalType = pending.transition
                        trace("B arrival question observed kind=${pending.transition}")
                    }
                }
                else -> if (!unexpectedPrompt) {
                    unexpectedPrompt = true
                    trace("Unexpected other prompt; left unanswered, preserving actual app behavior")
                }
            }
        }
        try {
            val priorMock = shell("cmd appops get com.android.shell android:mock_location")
            check(priorMock.contains("No operations.") || priorMock.contains("MOCK_LOCATION: default"))
            check(!shell("dumpsys location").contains("provider [mock]"))
            accuracyBefore = setLocationAccuracy(device, true)
            shell("cmd appops set com.android.shell android:mock_location allow")
            for (provider in listOf("gps", "network")) {
                shell("cmd location providers add-test-provider $provider")
                providers += provider
                shell("cmd location providers set-test-provider-enabled $provider true")
            }
            check(prefs.edit().putBoolean("enabled", true).putBoolean("quick_departure_enabled", true)
                .putInt("dwell_minutes", 5).commit())
            repeat(3) { fix(0.0); delay(2_000L) }
            db.withTransaction {
                places.forEach { dao.upsertPlace(it) }
                configs.forEach {
                    dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(
                        id = it.getLong("id"), placeUuid = it.getString("place_uuid"),
                        enabled = it.getInt("enabled") != 0, enterEnabled = it.getInt("enter_enabled") != 0,
                        exitEnabled = it.getInt("exit_enabled") != 0, enterAction = it.getString("enter_action"),
                        exitAction = it.getString("exit_action"), createdAt = it.getLong("created_at"),
                        updatedAt = it.getLong("updated_at")))
                }
                optouts.forEach {
                    dao.insertGeofenceTransitionLog(com.gernalix.luoghi.data.PlaceGeofenceTransitionLogEntity(
                        placeUuid = it.getString("place_uuid"), transition = "USER_OPT_OUT", bucket = 0,
                        createdAt = it.getLong("created_at")))
                }
            }
            assertEquals(places.size, dao.listAllPlacesForBackup().size)
            // Test starts from an already-confirmed visit at A; all geometry/rules remain real.
            shell("am start -W -n ${context.packageName}/com.gernalix.personalhub.shortcut.PlacesShortcutActivity")
            check(device.wait(Until.hasObject(By.text("Not checked in")), 20_000))
            PlaceRepository(context).recordManualCheckIn(a.uuid, System.currentTimeMillis() - 2_000L)
            val registration = PlaceGeofenceRegistrar(context, dao).reconcile(refreshAnchor = true)
            trace("Imported ${places.size} real places; registration=$registration")
            withTimeout(90_000L) {
                while (true) {
                    fix(0.0)
                    val ids = platformIds()
                    if (a.uuid in ids && ids.size == 100 && "places-coverage-boundary" in ids) break
                    delay(2_000L)
                }
            }
            observeCoverage("START")
            val initialIds = platformIds()
            result.put("initial_slots", initialIds.size).put("initial_b_registered", b.uuid in initialIds)
            val startRow = page("coverage").first()
            assertTrue("Initial registration must be acknowledged", startRow.getBoolean("acknowledged"))
            val selected = startRow.getJSONArray("selected").objects().map { it.getString("place_uuid") }.toSet()
            assertEquals(initialIds - "places-coverage-boundary", selected)
            assertEquals(scenario.getInt("eligible_count"), startRow.getInt("eligible"))
            // Do not demand the adaptive monitor for a native-route test. Record whether it starts normally.
            repeat(10) {
                fix(0.0)
                if (notifications.activeNotifications.any { it.notification.channelId == "places_departure_monitor" }) return@repeat
                delay(1_000L)
            }
            val monitor = notifications.activeNotifications.any { it.notification.channelId == "places_departure_monitor" }
            result.put("adaptive_monitor_at_start", monitor)
            trace("Stationary A, adaptive monitor=$monitor")
            device.pressHome()
            if (device.isScreenOn) device.sleep()
            assertTrue("Screen off before moving", !device.isScreenOn)
            val departure = clock()
            val travelMs = kotlin.math.ceil(distance / speed * 1000).toLong()
            val steps = kotlin.math.ceil(travelMs / 5000.0).toInt()
            for (step in 1..steps) {
                val scheduled = departure + travelMs * step / steps
                delay((scheduled - clock()).coerceAtLeast(0))
                fix(step.toDouble() / steps)
                inspectQuestion()
                if (step % 3 == 0 || step == steps) observeCoverage("MOVE $step/$steps")
            }
            val arrival = clock()
            result.put("travel_ms", arrival - departure).put("b_registered_at_arrival", b.uuid in platformIds())
            trace("Reached B; hold real five-minute dwell, no forced refresh or transition")
            val deadline = arrival + 450_000L
            var lastSample = 0L
            while (clock() < deadline && arrivalAsked == null) {
                fix(1.0)
                inspectQuestion()
                if (clock() - lastSample >= 30_000L) {
                    observeCoverage("HOLD_B")
                    lastSample = clock()
                }
                if (arrivalAsked == null) delay(4_000L)
            }
            observeCoverage("END_DWELL")
            if (arrivalAsked != null) {
                val p = requireNotNull(dao.pendingGeofencePrompt())
                assertEquals(b.uuid, p.placeUuid)
                assertTrue(dao.listEvents().none { it.placeId == b.uuid })
                confirmQuestion()
                withTimeout(20_000L) {
                    while (dao.listEvents().none { it.placeId == b.uuid && it.eventType == "CHECK_IN" }) {
                        fix(1.0); delay(500L)
                    }
                }
                trace("B arrival Yes applied")
            } else trace("B arrival not delivered by deadline")
            val events = dao.listEvents().sortedBy { it.timestamp }
            val aEvents = events.filter { it.placeId == a.uuid }.map { it.eventType }
            val bEvents = events.filter { it.placeId == b.uuid }.map { it.eventType }
            val transitionRows = dao.listGeofenceTransitionLogForBackup()
            val promptRows = page("notification")
            val bRows = page("transition", b.uuid)
            result.put("a_events", org.json.JSONArray(aEvents)).put("b_events", org.json.JSONArray(bEvents))
                .put("a_exit_source", if (transitionRows.any { it.placeUuid == a.uuid && it.transition == "EXIT_ADAPTIVE" }) "ADAPTIVE_MARKER_PRESENT" else "NO_ADAPTIVE_MARKER")
                .put("b_native_dwell", transitionRows.any { it.placeUuid == b.uuid && it.transition == "DWELL" })
                .put("notification_statuses", org.json.JSONArray(promptRows.map {
                    org.json.JSONObject().put("place", when (it.optString("place_uuid")) { a.uuid -> "A"; b.uuid -> "B"; else -> "OTHER" })
                        .put("type", it.optString("prompt_type")).put("status", it.optString("status"))
                        .put("fix_to_post_ms", it.opt("notification_latency_ms") ?: org.json.JSONObject.NULL)
                }))
                .put("b_diagnostic_outcomes", org.json.JSONArray(bRows.map { it.optString("outcome") }))
            trace("Final A_events=$aEvents B_events=$bEvents B_dwell=${result.optBoolean("b_native_dwell")}")
            assertTrue("Platform slot cap exceeded", maxSlots <= 100)
            assertTrue("B notification missing", arrivalAsked != null)
            assertTrue("B arrived before five-minute dwell", arrivalAsked!! - requireNotNull(firstPossiblyInsideB) >= 295_000L)
            assertTrue("B did not become registered", sawB)
            assertEquals(listOf("CHECK_IN", "CHECK_OUT"), aEvents)
            assertEquals(listOf("CHECK_IN"), bEvents)
            assertEquals(3, events.size)
            assertTrue("Unexpected other prompt", !unexpectedPrompt)
            assertTrue("B confirmation not reflected in diagnostic notification history",
                promptRows.any { it.optString("place_uuid") == b.uuid && it.optString("status") == "YES" })
            result.put("functional_pass", true)
        } finally {
            result.put("max_platform_slots", maxSlots).put("unexpected_prompt", unexpectedPrompt)
                .put("b_first_registered_ms", bRegistrationMs ?: org.json.JSONObject.NULL)
                .put("a_exit_question_latency_ms", checkoutAsked?.let { t -> firstOutsideA?.let { t - it } } ?: org.json.JSONObject.NULL)
                .put("b_arrival_question_latency_ms", arrivalAsked?.let { t -> firstPossiblyInsideB?.let { t - it } } ?: org.json.JSONObject.NULL)
                .put("a_checkout_answer_sent", checkoutAnswered).put("b_arrival_type", arrivalType ?: org.json.JSONObject.NULL)
                .put("finished_at_ms", System.currentTimeMillis())
            java.io.File(context.filesDir, "qa-real-places-result.json").writeText(result.toString())
            try {
                for (provider in providers.asReversed()) shell("cmd location providers remove-test-provider $provider")
            } finally {
                shell("cmd appops set com.android.shell android:mock_location default")
                if (!device.isScreenOn) device.wakeUp()
                if (accuracyBefore == false) setLocationAccuracy(device, false)
            }
        }
        check(!shell("dumpsys location").contains("provider [mock]"))
    }

    private suspend fun verifyOverlap(
        dao: PlaceDao, repo: PlaceRepository, home: String, library: String, providers: List<String>,
    ) {
        val overlapping = setOf(home, library)
        val priorEntries = overlapping.sumOf { id -> geofenceEvents(dao, id).count { it == "CHECK_IN" } }
        val priorExits = overlapping.sumOf { id -> geofenceEvents(dao, id).count { it == "CHECK_OUT" } }
        val before = dao.listGeofenceTransitionLogForBackup().filter { it.transition == "DWELL" }.map { it.id }.toSet()
        repo.savePlace(library, "Biblioteca QA", null, 36.0, -30.0, 310.0, null, null)
        await("overlapping fences registered", providers, OUTSIDE) {
            geofencer().lineSequence().any { "id:$library " in it && "36.000000" in it }
        }
        await("both dwell signals with a single question", providers, 36.0) {
            val signals = dao.listGeofenceTransitionLogForBackup()
            val dwelled = signals.filter { it.transition == "DWELL" && it.id !in before }.map { it.placeUuid }.toSet()
            overlapping.all(dwelled::contains) && question != null
        }
        val proposed = requireNotNull(dao.pendingGeofencePrompt()).placeUuid
        assertTrue(proposed in overlapping)
        assertEquals(1, notifications.activeNotifications.count { it.tag == "places:geofence:question" })
        val device = UiDevice.getInstance(instrumentation)
        val choiceTitle = "Are you at one of these places?"
        assertEquals(choiceTitle, title())
        assertTrue(requireNotNull(question).notification.contentIntent.isActivity)
        assertTrue(device.openNotification())
        requireNotNull(device.wait(Until.findObject(By.pkg("com.android.systemui").text(choiceTitle)), 10_000)).click()
        val chosenName = requireNotNull(dao.getPlace(proposed)).nickname
        for (id in overlapping) {
            val name = requireNotNull(dao.getPlace(id)).nickname
            assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName).text(name)), 15_000))
        }
        val priorChosen = geofenceEvents(dao, proposed).count { it == "CHECK_IN" }
        requireNotNull(device.findObject(By.pkg(context.packageName).text(chosenName))).click()
        await("only the chosen overlap visit confirmed", providers, 36.0) {
            overlapping.sumOf { id -> geofenceEvents(dao, id).count { it == "CHECK_IN" } } == priorEntries + 1 && question == null
        }
        assertEquals(priorChosen + 1, geofenceEvents(dao, proposed).count { it == "CHECK_IN" })
        await("checkout for the confirmed overlap visit", providers, OUTSIDE) {
            title() == "Have you left $chosenName?"
        }
        confirmQuestion()
        await("closed overlap visit", providers, OUTSIDE) {
            overlapping.sumOf { id -> geofenceEvents(dao, id).count { it == "CHECK_OUT" } } == priorExits + 1 && question == null
        }
        Log.i(TAG, "Both overlapping DWELL events delivered; one question and one confirmed visit")
        repo.savePlace(library, "Biblioteca QA", null, 36.05, -30.0, 310.0, null, null)
    }

    private suspend fun verifyCoverageRenewal(
        database: PersonalHubDatabase, search: PlaceEntity, providers: List<String>,
    ) {
        val dao = database.placeDao()
        val nearby = List(100) { index -> legacyPlace("Zona iniziale QA $index", OUTSIDE + 0.015 + index * 0.00001, 100.0) }
        val destination = List(35) { index -> legacyPlace("Zona destinazione QA $index", 36.43 + index * 0.00001, 100.0) }
        val fixtures = nearby + destination
        database.withTransaction { fixtures.forEach { dao.upsertPlace(it) } }
        mockLocation(providers, OUTSIDE)
        PlacesProfileRuntime.restoreActiveProfile(context)
        await("99 nearby places and a 1 km macro with search still logically enabled", providers, OUTSIDE) {
            val dump = geofencer()
            countRegistered(dump) == 100 && macroAt(dump, "36.150000") && !registered(dump, search.uuid)
        }
        assertTrue(requireNotNull(dao.geofenceConfig(search.uuid)).enabled)
        val before = registeredFixtures(geofencer(), fixtures)
        assertTrue(nearby.count { it.uuid in before } >= 95)
        assertTrue(dao.listEvents().none { it.placeId == search.uuid })
        Log.i(TAG, "Overflow before movement: 100 slots, macro=1000m; Maps-only place enabled in DB and absent from Play Services")

        // Only a genuine Play Services transition can trigger refresh during movement.
        val stage = 36.393
        await("destination slots and macro relocate after boundary exit", providers, stage) {
            val dump = geofencer()
            countRegistered(dump) == 100 && macroAt(dump, "36.393000") && registered(dump, search.uuid)
        }
        val after = registeredFixtures(geofencer(), fixtures)
        assertTrue((before - after).isNotEmpty())
        assertTrue(destination.any { it.uuid in after - before })
        assertTrue(dao.listEvents().none { it.placeId == search.uuid })
        assertNull(question)
        Log.i(TAG, "Coverage renewed by Google Play Services: slots replaced=${(before - after).size}; search=${search.uuid}; macro=36.393000/1000m; zero visits before entry")
        verifyVisit(dao, search, providers, exitLatitude = stage)
        assertTrue(dao.listEvents().filter { it.placeId == search.uuid }.all { it.source == "Luoghi geofence" })
        Log.i(TAG, "Overflow baseline for reboot: search=${search.uuid} total=${dao.listAllPlacesForBackup().size}")
    }

    private fun macroAt(dump: String, latitude: String): Boolean =
        dump.lineSequence().any { "id:places-coverage-boundary " in it && latitude in it && "1000m" in it }

    private fun registeredFixtures(dump: String, fixtures: List<PlaceEntity>): Set<String> =
        fixtures.filter { registered(dump, it.uuid) }.mapTo(hashSetOf()) { it.uuid }

    private fun legacyPlace(name: String, lat: Double, radius: Double?) =
        PlaceEntity(uuid = UUID.randomUUID().toString(), nickname = name, lat = lat, lon = -30.0, radiusM = radius)

    private fun registered(dump: String, id: String) =
        dump.lineSequence().any { "id:$id " in it && "dwell=60000ms" in it && context.packageName in it }

    private fun countRegistered(dump: String) =
        dump.lineSequence().count { "Geofence[CIRCLE id:" in it && context.packageName in it }

    private suspend fun verifyVisit(
        dao: PlaceDao, place: PlaceEntity, providers: List<String>, exitLatitude: Double = OUTSIDE,
    ) {
        val lat = requireNotNull(place.lat)
        assertEquals(-30.0, requireNotNull(place.lon), 0.000001)
        assertNull(dao.pendingGeofencePrompt())
        await("ENTER ${place.nickname}", providers, lat) { signalExists(dao, place.uuid, "ENTER") }
        val eventsBeforeAnswer = geofenceEvents(dao, place.uuid)
        assertTrue(eventsBeforeAnswer.isEmpty())
        await("DWELL and check-in question ${place.nickname}", providers, lat) {
            signalExists(dao, place.uuid, "DWELL") && title() == "Are you at ${place.nickname}?"
        }
        assertEquals(eventsBeforeAnswer, geofenceEvents(dao, place.uuid))
        confirmQuestion()
        await("confirmed check-in ${place.nickname}", providers, lat) {
            geofenceEvents(dao, place.uuid) == listOf("CHECK_IN") && question == null
        }
        await("EXIT and check-out question ${place.nickname}", providers, exitLatitude) {
            signalExists(dao, place.uuid, "EXIT") && title() == "Have you left ${place.nickname}?"
        }
        assertEquals(listOf("CHECK_IN"), geofenceEvents(dao, place.uuid))
        confirmQuestion()
        await("confirmed check-out ${place.nickname}", providers, exitLatitude) {
            geofenceEvents(dao, place.uuid) == listOf("CHECK_IN", "CHECK_OUT") && question == null
        }
        val signals = dao.listGeofenceTransitionLogForBackup().filter { it.placeUuid == place.uuid }.map { it.transition }
        assertTrue(signals.containsAll(listOf("ENTER", "DWELL", "EXIT", "CONFIRMED_CHECK_IN", "CONFIRMED_CHECK_OUT")))
        Log.i(TAG, "${place.nickname}: signals=$signals; visit=${geofenceEvents(dao, place.uuid)}")
    }

    private fun title() = question?.notification?.extras?.getCharSequence("android.title")?.toString()

    private fun confirmQuestion() {
        val actions = requireNotNull(question).notification.actions
        assertEquals(listOf("Yes", "No"), actions.map { it.title.toString() })
        assertTrue(actions.first().actionIntent.isBroadcast)
        actions.first().actionIntent.send()
    }

    private suspend fun geofenceEvents(dao: PlaceDao, id: String) = dao.listEvents()
        .filter { it.placeId == id && it.source == "Luoghi geofence" }
        .sortedBy { it.timestamp }
        .map { it.eventType }

    private suspend fun signalExists(dao: PlaceDao, id: String, kind: String) = dao.listGeofenceTransitionLogForBackup()
        .any { it.placeUuid == id && it.transition == kind }

    private suspend fun await(description: String, providers: List<String>, latitude: Double, ready: suspend () -> Boolean) {
        repeat(33) {
            mockLocation(providers, latitude)
            if (ready()) return
            delay(5_000)
        }
        error("Timed out waiting for $description")
    }

    private fun mockLocation(providers: List<String>, latitude: Double) {
        for (provider in providers) {
            shell("cmd location providers set-test-provider-location $provider --location $latitude,-30.0 --accuracy 5")
        }
    }

    private fun geofencer() = shell(
        "dumpsys activity service com.google.android.gms/com.google.android.location.internal.GoogleLocationManagerService"
    )

    private fun requireIsolatedAvd() {
        check(context.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]+")))
        check(Build.MODEL.contains("sdk", ignoreCase = true) && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getArguments().getString("geofenceAvdAuthorized") == "true")
        check(shell("getprop ro.kernel.qemu") == "1")
        check(context.applicationContext is PersonalHubApplication)
        check(DatabaseStartupGate.status(context).ready) { "Start the isolated QA app normally before inserting fixtures" }
        check(DatabaseProfiles.activeProfileId(context) == DatabaseProfiles.DEFAULT_PROFILE_ID)
        // Existing scenarios explicitly exercise the optional confirmation mode.
        check(context.getSharedPreferences("places_geofence_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automatic_visits", false).commit())
    }

    private fun shell(command: String): String {
        val (stdout, stdin, stderr) = instrumentation.uiAutomation.executeShellCommandRwe(command)
        stdin.close()
        val output = ParcelFileDescriptor.AutoCloseInputStream(stdout).bufferedReader().use { it.readText() }
        val error = ParcelFileDescriptor.AutoCloseInputStream(stderr).bufferedReader().use { it.readText() }
        check(error.isBlank()) { "AVD command failed: $command\n$error" }
        return output.trim()
    }

    private companion object {
        const val TAG = "PlacesGeofenceAvd"
        const val OUTSIDE = 36.15
    }
}
