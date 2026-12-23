package com.gernalix.personalhub

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.activity.compose.setContent
import androidx.work.WorkManager
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceTransition
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceGeofenceConfigEntity
import android.os.Build
import android.provider.Settings
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsProperties
import com.gernalix.luoghi.ADDRESS_FIELD_TAG
import com.gernalix.luoghi.ADDRESS_SUGGESTIONS_TAG
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import com.gernalix.luoghi.R as PlacesR

/** Actual module, location source, editor and Room roundtrip on an isolated emulator package. */
class PlacesEditorLocationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<com.gernalix.luoghi.MainActivity>()
    private fun context(): Context = ApplicationProvider.getApplicationContext<Context>().also {
        check(it.packageName.matches(Regex("com\\.gernalix\\.personalhub\\.qa[0-9]*")))
        check(Build.MODEL.contains("sdk", true) && Build.HARDWARE in listOf("ranchu", "goldfish"))
    }
    private fun hideKeyboard() = compose.runOnIdle {
        androidx.core.view.WindowInsetsControllerCompat(compose.activity.window, compose.activity.window.decorView)
            .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
    }
    private fun openEditor(context: Context) {
        // Fresh emulator profiles prepare the database before Places can draw.
        compose.waitUntil(30_000) {
            runCatching {
                compose.onAllNodesWithContentDescription(context.getString(PlacesR.string.new_place))
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        compose.onNodeWithContentDescription(context.getString(PlacesR.string.new_place)).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(ADDRESS_FIELD_TAG).fetchSemanticsNodes().isNotEmpty()
        }
    }
    @Test fun rapidAndroidInputPreservesAllPlaceEditorFields() {
        val context = context()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            .substringBefore('/')
        openEditor(context)
        try {
            for ((label, expected) in listOf(
                PlacesR.string.nickname to "PHQANoMatch72",
                PlacesR.string.radius_m to "123.45",
                PlacesR.string.notes to "PHQA_first_line_second_line",
                PlacesR.string.place_tags to "PHQATagAlpha,PHQATagBeta",
            )) {
                hideKeyboard()
                val editor = compose.onNode(hasSetTextAction() and hasText(context.getString(label)))
                editor.performScrollTo()
                if (editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].isNotEmpty()) {
                    editor.performTextClearance()
                }
                editor.performClick()
                editor.assertIsFocused()
                compose.waitForIdle()
                // Hiding/reopening the IME above changes the Android input connection
                // asynchronously. Inject only after the focused editor accepts text;
                // the entire burst below remains unslowed and every character is asserted.
                compose.waitUntil(5_000) {
                    context.getSystemService(InputMethodManager::class.java).isAcceptingText
                }
                // As in HubEditorKeyboardEmulatorTest, also wait for the IME window to settle.
                assertTrue(device.wait(Until.hasObject(By.pkg(ime)), 10_000))
                device.waitForIdle()
                assertEquals(context.packageName, device.currentPackageName)
                val output = InstrumentationRegistry.getInstrumentation().uiAutomation
                    .executeShellCommand("input text $expected")
                ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
                assertEquals(expected, editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            }
        } finally {
            hideKeyboard()
            compose.onNodeWithText(context.getString(PlacesR.string.cancel)).performClick()
        }
    }
    @Test fun offlinePrefixSavesTheChosenEntranceWithoutPlacesKey() {
        val context = context()
        check(listOf("google-places.enc", "google-places.pending").none {
            context.noBackupFilesDir.resolve(it).exists()
        })
        val repository = PlaceRepository(context)
        val dao = PersonalHubDatabase.get(context).placeDao()
        val name = "PH address QA ${System.currentTimeMillis()}"
        var uuid: String? = null
        try {
            openEditor(context)
            compose.onNode(hasSetTextAction() and hasText(context.getString(PlacesR.string.nickname)))
                .performTextReplacement(name)
            compose.onNodeWithTag(ADDRESS_FIELD_TAG).performScrollTo()
                .performTextReplacement("Christians")
            hideKeyboard()
            val row = hasAnyAncestor(hasTestTag(ADDRESS_SUGGESTIONS_TAG)) and hasText("Christiansborg Slotsplads 1")
            compose.waitUntil(15_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(PlacesR.string.address_suggestions_android)).assertDoesNotExist()
            compose.onNode(row).performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag(ADDRESS_SUGGESTIONS_TAG).fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodes(hasText(context.getString(PlacesR.string.save)) and isEnabled())
                        .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(context.getString(PlacesR.string.save)).performClick()
            compose.waitUntil(10_000) { dao.listPlacesBlocking().any { it.nickname == name } }
            val saved = dao.listPlacesBlocking().single { it.nickname == name }
            uuid = saved.uuid
            assertEquals("Christiansborg Slotsplads 1, 1218 København K, Denmark", saved.address)
            assertEquals(55.6756375, requireNotNull(saved.lat), 0.000001)
            assertEquals(12.5817695, requireNotNull(saved.lon), 0.000001)
        } finally {
            runBlocking { uuid?.let { repository.deletePlace(it) } }
        }
    }

    private fun awaitNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(30_000) {
            runCatching { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
        return compose.onNode(matcher)
    }

    @Test fun publicCatalogAddsRealShopWithTagsAndRadiusWithoutInventingAVisit() {
        val app = context()
        val repo = PlaceRepository(app)
        val dao = PersonalHubDatabase.get(app).placeDao()
        val before = dao.listPlacesBlocking().mapTo(mutableSetOf()) { it.uuid }
        val eventCount = dao.countEventsBlocking()
        val address = "Axel Heides Gade 7C, 2300 København S"
        fun created() = dao.listPlacesBlocking().filter { it.uuid !in before && it.address == address }
        try {
            awaitNode(hasTestTag("places-public")).performClick()
            awaitNode(hasTestTag("places-public-search")).performTextReplacement("Netto Axel Heides")
            hideKeyboard()
            awaitNode(hasTestTag("public-osm:n677512543")).performClick()
            awaitNode(hasText("alimentari", substring = true)).assertExists()
            compose.onNodeWithText(app.getString(PlacesR.string.public_add)).performClick()
            awaitNode(hasSetTextAction() and hasText("Netto")).assertExists()
            compose.onNode(hasSetTextAction() and hasText("35")).assertExists()
            awaitNode(hasText(app.getString(PlacesR.string.save)) and isEnabled()).performClick()
            compose.waitUntil(10_000) { created().isNotEmpty() }
            val place = created().single()
            assertEquals("Netto", place.nickname)
            assertEquals(35.0, requireNotNull(place.radiusM), 0.001)
            assertEquals(55.6601982, requireNotNull(place.lat), 0.000001)
            assertEquals(12.5727309, requireNotNull(place.lon), 0.000001)
            runBlocking {
                val tags = repo.tagsForPlace(place.uuid).map { it.name }
                assertTrue(tags.toString(), tags.containsAll(listOf("netto", "alimentari", "negozio")))
                val meta = dao.catalogSnapshots(listOf(place.uuid)).single()
                assertTrue(meta.rawJson.contains("osm:n677512543"))
            }
            assertEquals(eventCount, dao.countEventsBlocking())
        } finally {
            runBlocking { created().forEach { repo.deletePlace(it.uuid) } }
        }
    }

    @Test fun overlapNotificationOpensCandidatesAndNewPlaceSavesOriginalVisitOnce() {
        val app = context()
        awaitNode(hasTestTag("places-public"))
        val dao = PersonalHubDatabase.get(app).placeDao()
        val repo = PlaceRepository(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        check(manager.areNotificationsEnabled())
        val stamp = System.currentTimeMillis() - 5_000
        val location = LocationSample(55.42, 12.42, 5.0, capturedAt = stamp)
        val names = listOf("PHQA west $stamp", "PHQA east $stamp")
        val name = "PHQA Pharmacy $stamp"
        val before = dao.countEventsBlocking()
        fun created() = dao.listPlacesBlocking().filter { it.nickname == name }
        fun prompt() = manager.activeNotifications.singleOrNull { it.tag == "places:geofence:question" }?.notification
        try {
            runBlocking {
                for (id in names) {
                    dao.upsertPlace(PlaceEntity(uuid = id, nickname = id, lat = location.latitude,
                        lon = location.longitude, radiusM = 45.0))
                    dao.upsertGeofenceConfig(PlaceGeofenceConfigEntity(placeUuid = id))
                }
                // A single delivered fence must still include the second matching place.
                PlaceGeofenceReceiver.handleTransitions(app, names.take(1), PlaceGeofenceTransition.DWELL, stamp, location)
            }
            compose.waitUntil(8_000) { prompt() != null }
            val notification = requireNotNull(prompt())
            val title = app.getString(PlacesR.string.geofence_choose_title)
            assertEquals(title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            val options = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle() else null
            notification.contentIntent.send(app, 0, null, null, null, null, options)
            awaitNode(hasText(title))
            names.forEach { awaitNode(hasText(it)).assertExists() }
            compose.onNodeWithText(app.getString(PlacesR.string.geofence_choose_none)).assertExists()
            compose.onNodeWithText(app.getString(PlacesR.string.geofence_choose_new)).performClick()
            awaitNode(hasSetTextAction() and hasText(app.getString(PlacesR.string.nickname))).performTextReplacement(name)
            assertEquals(before, dao.countEventsBlocking())
            awaitNode(hasText(app.getString(PlacesR.string.geofence_save_and_check_in)) and isEnabled()).performClick()
            compose.waitUntil(15_000) { created().isNotEmpty() && dao.countEventsBlocking() > before }
            val place = created().single()
            val visit = dao.listEventsBlocking().single { it.placeId == place.uuid }
            assertEquals(stamp, visit.timestamp)
            assertEquals(location.latitude, requireNotNull(visit.lat), 0.000001)
            assertEquals(location.longitude, requireNotNull(visit.lon), 0.000001)
            assertEquals(visit.lat, place.lat)
            assertEquals(visit.lon, place.lon)
            assertEquals(before + 1, dao.countEventsBlocking())
            assertTrue(runBlocking { repo.tagsForPlace(place.uuid).isNotEmpty() })
            compose.waitUntil(10_000) { prompt() == null }
        } finally {
            runBlocking {
                created().forEach { place ->
                    dao.listEventsBlocking().filter { it.placeId == place.uuid }.forEach { repo.deleteHistoryEvent(it.id) }
                    repo.deletePlace(place.uuid)
                }
                names.forEach { repo.deletePlace(it) }
            }
        }
    }

    @Test fun firstPublicDwellCreatesOneVisitWithStoreMetadata() {
        val app = context()
        awaitNode(hasTestTag("places-public"))
        val dao = PersonalHubDatabase.get(app).placeDao()
        val repo = PlaceRepository(app)
        val stamp = System.currentTimeMillis() - 1_000
        val fix = LocationSample(55.6601982, 12.5727309, 4.0, capturedAt = stamp)
        val ids = listOf("osm:n677512543")
        val before = dao.listPlacesBlocking().mapTo(hashSetOf()) { it.uuid }
        val eventsBefore = dao.countEventsBlocking()
        fun added() = dao.listPlacesBlocking().filter { it.uuid !in before &&
            it.nickname == "Netto" && it.address.orEmpty().startsWith("Axel Heides Gade 7C") }
        try {
            runBlocking {
                repeat(2) {
                    PlaceGeofenceReceiver.handleTransitions(app, ids, PlaceGeofenceTransition.DWELL, stamp, fix)
                }
            }
            val saved = added().single()
            val visit = dao.listEventsBlocking().single { it.placeId == saved.uuid }
            assertEquals(eventsBefore + 1, dao.countEventsBlocking())
            assertEquals(stamp, visit.timestamp)
            assertEquals(35.0, requireNotNull(saved.radiusM), 0.0)
            runBlocking {
                assertTrue(dao.catalogSnapshots(listOf(saved.uuid)).single().rawJson.contains("opening_hours"))
                assertTrue(repo.tagsForPlace(saved.uuid).map { it.name }.containsAll(listOf("netto", "alimentari", "negozio")))
            }
        } finally {
            runBlocking {
                added().forEach { place ->
                    dao.listEventsBlocking().filter { it.placeId == place.uuid }.forEach { repo.deleteHistoryEvent(it.id) }
                    repo.deletePlace(place.uuid)
                }
            }
        }
    }

    @Test fun updatesAreOptInAndTurningThemOffCancelsBothTasks() {
        val app = context()
        awaitNode(hasTestTag("places-public"))
        val work = WorkManager.getInstance(app)
        fun scheduled(part: String) = work.getWorkInfosForUniqueWork("places-offline-catalog-$part")
            .get(5, java.util.concurrent.TimeUnit.SECONDS).count { !it.state.isFinished }
        compose.runOnIdle {
            compose.activity.setContent {
                androidx.compose.material3.MaterialTheme {
                    com.gernalix.personalhub.capsules.settings.HubSettings {}
                }
            }
        }
        val updates = awaitNode(hasTestTag("places-catalog-updates"))
        updates.performScrollTo().assertIsOff()
        compose.onNodeWithTag("places-google-unmatched").assertIsOff()
        val catalogs = listOf("places", "addresses")
        assertTrue(catalogs.all { scheduled(it) == 0 })
        try {
            updates.performClick()
            compose.waitUntil(10_000) { catalogs.all { scheduled(it) == 1 } }
            awaitNode(hasTestTag("places-catalog-updates") and isEnabled()).assertIsOn()
            compose.onNodeWithTag("places-google-unmatched").assertIsOff()
        } finally {
            if (compose.onAllNodes(hasTestTag("places-catalog-updates") and isOn()).fetchSemanticsNodes().isNotEmpty()) {
                updates.performScrollTo().performClick()
            }
        }
        compose.waitUntil(10_000) { catalogs.all { scheduled(it) == 0 } }
        awaitNode(hasTestTag("places-catalog-updates") and isEnabled()).assertIsOff()
    }

    @Test fun currentGpsCreatesAPlaceAndLaterAddressEditingKeepsItsCoordinates() {
        val context = context()
        val repository = PlaceRepository(context)
        val dao = PersonalHubDatabase.get(context).placeDao()
        val name = "PH GPS editor ${System.currentTimeMillis()}"
        var uuid: String? = null
        val eventsBefore = dao.countEventsBlocking()
        try {
            openEditor(context)
            compose.onNode(hasSetTextAction() and hasText(context.getString(PlacesR.string.nickname))).performTextReplacement(name)
            hideKeyboard()
            compose.onNodeWithText(context.getString(PlacesR.string.place_use_current_location)).performScrollTo().performClick()
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText(context.getString(PlacesR.string.place_current_location_selected)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(context.getString(PlacesR.string.save)).performClick()
            compose.waitUntil(10_000) { dao.listPlacesBlocking().any { it.nickname == name } }
            val before = dao.listPlacesBlocking().single { it.nickname == name }
            uuid = before.uuid
            assertNotNull(before.lat)
            assertNotNull(before.lon)
            assertEquals("Creating a saved place must not invent a visit", eventsBefore, dao.countEventsBlocking())
            val actions = context.getString(PlacesR.string.place_actions_format, name)
            compose.onNodeWithTag("places-home-list").performScrollToNode(hasContentDescription(actions))
            compose.onNodeWithContentDescription(actions).performClick()
            compose.onNodeWithText(context.getString(PlacesR.string.edit_place)).performClick()
            compose.onNodeWithText(context.getString(PlacesR.string.place_saved_location_preserved)).assertExists()
            compose.onNodeWithTag(ADDRESS_FIELD_TAG).performTextReplacement("Nørrebrogade 12A, København")
            hideKeyboard()
            compose.onNodeWithText(context.getString(PlacesR.string.save)).performClick()
            compose.waitUntil(10_000) { runBlocking { dao.getPlace(before.uuid)?.address == "Nørrebrogade 12A, København" } }
            val after = runBlocking { dao.getPlace(before.uuid) }!!
            assertEquals(before.lat, after.lat)
            assertEquals(before.lon, after.lon)
            assertEquals(eventsBefore, dao.countEventsBlocking())
        } finally {
            runBlocking { uuid?.let { repository.deletePlace(it) } }
        }
    }
}
