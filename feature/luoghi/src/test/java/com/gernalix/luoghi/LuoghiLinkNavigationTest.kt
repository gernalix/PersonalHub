package com.gernalix.luoghi

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.WorkManager
import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.location.LocationSource
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.luoghi.hub.PlacesHubAdapter
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.ui.HubTimeFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// Use a separate sandbox for the process-wide Hub Context and WorkManager fixtures.
@Config(
    sdk = [35],
    application = Application::class,
    instrumentedPackages = ["com.gernalix.personalhub.core.hubcontext"],
)
class LuoghiLinkNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val place = PlaceEntity(uuid = "fixture-place", nickname = "Fixture place")
    private val otherPlace = PlaceEntity(uuid = "fixture-other-place", nickname = "Other fixture place")

    private var viewModelJob: Job? = null

    @Before fun seedPlace() = runBlocking {
        resetDatabase()
        HubContextRuntime.initialize(context, emptyList())
        if (!WorkManager.isInitialized()) WorkManager.initialize(context, Configuration.Builder().setExecutor { }.build())
        val dao = PersonalHubDatabase.get(context).placeDao()
        dao.upsertPlace(place)
        dao.upsertPlace(otherPlace)
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)
    }

    @After fun resetDatabase() {
        // Closing the activity cancels its Room collectors. The last write can finish
        // before those collectors release SQLite, even if the UI is already idle.
        viewModelJob?.let { job ->
            compose.waitUntil(5_000) {
                if (!job.isCompleted) shadowOf(Looper.getMainLooper()).idle()
                job.isCompleted
            }
        }
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = false)
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test fun changingTheActionForTheSamePlaceMovesBetweenDetailAndEditor() {
        val view = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("personalhub://module/places?placeId=${place.uuid}"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch<MainActivity>(view).use { activity ->
            val detail = "hub-detail-places/place/${place.uuid}"
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(detail)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("place-editor").assertDoesNotExist()

            val edit = Intent(view).putExtra(HubDeepLinkContract.EXTRA_ACTION, HubDeepLinkContract.ACTION_EDIT)
            activity.onActivity {
                trackViewModel(it)
                instrumentation.callActivityOnNewIntent(it, edit)
            }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasSetTextAction() and hasText(place.nickname)).fetchSemanticsNodes().isNotEmpty()
            }

            activity.onActivity { instrumentation.callActivityOnNewIntent(it, Intent(view)) }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(detail)).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isEmpty()
            }
        }
    }

    @Test fun aCompletedSavePreservesTheNewerEditorAndItsDraft() {
        Robolectric.buildActivity(MainActivity::class.java, editIntent(place)).setup().usePlaces { activity ->
            waitForEditor(place.nickname)
            val firstName = "Saved first fixture"
            compose.onNode(textField(place.nickname)).performTextReplacement(firstName)
            val vm = compose.runOnIdle { ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java] }
            val editorJobs = vm.viewModelScope.coroutineContext.job.children
            val activeJobs = compose.runOnIdle { editorJobs.toSet() }
            val lock = DatabaseMutationCoordinator.mutex
            val owner = Any()
            check(lock.tryLock(owner))
            val save = try {
                compose.onNodeWithText(context.getString(R.string.save)).performClick()
                val saveJob = compose.runOnIdle { editorJobs.single { it !in activeJobs } }

                compose.runOnIdle { activity.newIntent(editIntent(otherPlace)) }
                waitForEditor(otherPlace.nickname)
                compose.onNode(textField(otherPlace.nickname)).performTextReplacement("Unsaved second fixture")
                saveJob
            } finally {
                lock.unlock(owner)
            }
            compose.waitUntil(5_000) { compose.runOnIdle { save.isCompleted } }
            compose.onNode(textField("Unsaved second fixture")).assertExists()
            runBlocking {
                val dao = PersonalHubDatabase.get(context).placeDao()
                assertEquals(firstName, dao.getPlace(place.uuid)?.nickname)
                assertEquals(otherPlace.nickname, dao.getPlace(otherPlace.uuid)?.nickname)
            }
        }
    }

    @Test fun savingOtherFieldsPreservesTagsAndAnExplicitClearRemovesThem() {
        val repository = PlaceRepository(context)
        val original = "Fixture, original tag"
        val added = "Fixture concurrent tag"
        runBlocking {
            // The user explicitly replaces the suggested tags before opening the editor.
            repository.backfillAutoTags()
            repository.setPlaceTags(place.uuid, listOf(original))
        }
        val intent = editIntent(place)
        Robolectric.buildActivity(MainActivity::class.java, intent).setup().usePlaces { activity ->
            waitForEditor(original)
            val assigned = runBlocking {
                repository.setPlaceTags(place.uuid, listOf(original, added))
                repository.tagsForPlace(place.uuid).associate { it.id to it.name }
            }
            assertEquals(setOf(original, added), assigned.values.toSet())

            val renamed = "Renamed fixture place"
            compose.onNode(textField(place.nickname)).performTextReplacement(renamed)
            saveAndWaitForEditorToClose()
            runBlocking {
                val dao = PersonalHubDatabase.get(context).placeDao()
                assertEquals(renamed, dao.getPlace(place.uuid)?.nickname)
                repository.backfillAutoTags()
                val current = repository.tagsForPlace(place.uuid)
                val proposed = current.single { it.name == "renamed fixture place" }
                assertEquals(assigned + (proposed.id to proposed.name), current.associate { it.id to it.name })
            }

            val reopen = Intent(intent).setData(
                requireNotNull(intent.data).buildUpon().appendQueryParameter("history_request", "reopen").build(),
            )
            compose.runOnIdle { activity.newIntent(reopen) }
            val reloadedTags = hasSetTextAction() and hasText(added, substring = true)
            compose.waitUntil(5_000) { compose.onAllNodes(reloadedTags).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(reloadedTags).performTextReplacement("")
            saveAndWaitForEditorToClose()
            assertEquals(emptyList<String>(), runBlocking {
                repository.backfillAutoTags()
                repository.tagsForPlace(place.uuid).map { it.name }
            })
        }
    }

    @Test fun aRejectedPlaceSaveKeepsTheDraftAndRetrySurvivesRecreation() {
        val db = PersonalHubDatabase.get(context)
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER reject_fixture_rename BEFORE UPDATE OF nickname ON places
            WHEN NEW.nickname = 'Retry fixture place'
            BEGIN SELECT RAISE(ABORT, 'Fixture save rejected'); END
            """.trimIndent(),
        )
        Robolectric.buildActivity(MainActivity::class.java, editIntent(place)).setup().usePlaces { activity ->
            waitForEditor(place.nickname)
            val updated = "Retry fixture place"
            compose.onNode(textField(place.nickname)).performTextReplacement(updated)
            val save = context.getString(R.string.save)
            compose.onNodeWithText(save).performClick()
            val error = context.getString(R.string.place_save_failed)
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText(error)).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText(save) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(textField(updated)).assertExists()
            assertEquals(place.nickname, runBlocking { db.placeDao().getPlace(place.uuid)?.nickname })

            sqlite.execSQL("DROP TRIGGER reject_fixture_rename")
            val lock = DatabaseMutationCoordinator.mutex
            val owner = Any()
            check(lock.tryLock(owner))
            try {
                compose.onNodeWithText(save).performClick()
                compose.runOnIdle { activity.recreate() }
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(save).assertIsNotEnabled()
            } finally {
                lock.unlock(owner)
            }
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isEmpty() }
            assertEquals(updated, runBlocking { db.placeDao().getPlace(place.uuid)?.nickname })
        }
    }

    @Test fun savingAnOptedInPlaceLaunchesSinceWhenForTheSavedRecord() {
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces { activity ->
            val newPlace = context.getString(R.string.new_place)
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(newPlace)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(newPlace).performClick()
            val name = "Fixture counter place"
            val nickname = context.getString(R.string.nickname)
            waitForEditor(nickname)
            compose.onNode(textField(nickname)).performTextReplacement(name)
            val optIn = context.getString(com.gernalix.personalhub.core.ui.R.string.since_when_create_counter)
            compose.onNodeWithText(optIn).performScrollTo().performClick()
            saveAndWaitForEditorToClose()

            val shadow = shadowOf(activity.get())
            compose.waitUntil(5_000) { compose.runOnIdle { shadow.peekNextStartedActivity() != null } }
            val launch = requireNotNull(shadow.nextStartedActivity)
            assertEquals(HubDeepLinkContract.ACTION_CREATE_SINCE_WHEN_INTERNAL, launch.action)
            val target = HubDeepLinkContract.parse(launch.data).target as HubDeepLinkContract.SinceWhenCreateTarget
            val saved = runBlocking { PersonalHubDatabase.get(context).placeDao().listPlaces().single { it.nickname == name } }
            assertEquals("places/place", target.source.entityType)
            assertEquals(saved.uuid, target.source.entityId)
            assertEquals(saved.createdAt, target.source.timestampSources.single().timestamp)
            assertEquals(true, target.startEnabled)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun aPhotoResultFromThePreviousEditorDoesNotAttachToTheNewDraft() {
        val png = java.io.ByteArrayOutputStream().use { out ->
            val image = android.graphics.Bitmap.createBitmap(3, 3, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            } finally { image.recycle() }
        }
        Robolectric.buildActivity(MainActivity::class.java, editIntent(place)).setup().usePlaces { activity ->
            waitForEditor(place.nickname)
            val photoAdd = context.getString(R.string.place_photo_add)
            val shadow = shadowOf(activity.get())
            val viewModel = compose.runOnIdle { ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java] }
            compose.onNodeWithText(photoAdd).performScrollTo().performClick()
            val originalPicker = requireNotNull(shadow.nextStartedActivityForResult)

            compose.runOnIdle { viewModel.editPlace(otherPlace) }
            waitForEditor(otherPlace.nickname)
            fun dispatchPhoto(requestCode: Int, photoUri: String) = compose.runOnIdle {
                val uri = Uri.parse(photoUri)
                shadowOf(activity.get().contentResolver).registerInputStreamSupplier(uri) { png.inputStream() }
                activity.get().activityResultRegistry.dispatchResult(
                    requestCode, Activity.RESULT_OK, Intent().setData(uri),
                )
            }
            dispatchPhoto(originalPicker.requestCode, "content://fixture/old-photo")
            compose.runOnIdle { assertEquals("", viewModel.state.value.form.photoUri) }

            compose.onNodeWithText(photoAdd).performScrollTo().performClick()
            val currentPicker = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals(listOf("image/*"), currentPicker.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
            assertTrue(originalPicker.requestCode != currentPicker.requestCode)
            compose.runOnIdle { assertEquals("", viewModel.state.value.form.photoUri) }
            val expected = "content://fixture/new-photo"
            dispatchPhoto(currentPicker.requestCode, expected)
            compose.waitUntil(5_000) { viewModel.state.value.form.photoUri == expected }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun aPermissionDenialFromThePreviousEditorDoesNotReachTheNewDraft() {
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces { activity ->
            val newPlace = context.getString(R.string.new_place)
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasContentDescription(newPlace)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(newPlace).performClick()
            val useLocation = context.getString(R.string.place_use_current_location)
            val denied = context.getString(R.string.place_location_permission_missing)
            val shadow = shadowOf(activity.get())
            waitForText(useLocation)
            compose.onNodeWithText(useLocation).performClick()
            val previous = requireNotNull(shadow.lastRequestedPermission)

            compose.runOnIdle {
                val viewModel = ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java]
                viewModel.newPlace()
                viewModel.updateNickname("New location fixture")
            }
            waitForEditor("New location fixture")
            compose.runOnIdle {
                activity.get().onRequestPermissionsResult(previous.requestCode, previous.requestedPermissions,
                    IntArray(previous.requestedPermissions.size) { PackageManager.PERMISSION_DENIED })
            }
            compose.onNodeWithText(denied).assertDoesNotExist()

            compose.onNodeWithText(useLocation).performClick()
            val current = requireNotNull(shadow.lastRequestedPermission)
            compose.runOnIdle {
                activity.get().onRequestPermissionsResult(current.requestCode, current.requestedPermissions,
                    IntArray(current.requestedPermissions.size) { PackageManager.PERMISSION_DENIED })
            }
            waitForText(denied)
        }
    }

    @Test fun twoCheckInTapsBeforeTheFirstWriteStartOnlyOneAttempt() {
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces { activity ->
            waitForText(context.getString(R.string.checkin_not_checked_in))
            val vm = compose.runOnIdle { ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java] }
            compose.waitUntil(5_000) { vm.state.value.dataLoaded }
            val db = PersonalHubDatabase.get(context)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val jobs = vm.viewModelScope.coroutineContext.job.children
            db.transactionExecutor.execute {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            val newJobs = try {
                check(entered.await(5, TimeUnit.SECONDS))
                compose.runOnIdle {
                    val originalJobs = jobs.toSet()
                    vm.onPrimaryCheckAction(displayedVisit = null, hasLocationPermission = true)
                    vm.onPrimaryCheckAction(displayedVisit = null, hasLocationPermission = true)
                    jobs.filter { it !in originalJobs }
                }
            } finally {
                release.countDown()
            }
            compose.waitUntil(5_000) { compose.runOnIdle { newJobs.all { it.isCompleted } } }
            assertEquals(1, runBlocking {
                db.placeDao().countCheckInAttemptsByOutcome("LOCATION_UNAVAILABLE")
            })
        }
    }

    @Test fun grantingCheckInPermissionDoesNotCheckOutAVisitOpenedMeanwhile() {
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces { activity ->
            waitForText(context.getString(R.string.checkin_not_checked_in))
            val vm = compose.runOnIdle { ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java] }
            compose.waitUntil(5_000) { vm.state.value.dataLoaded }
            compose.onNodeWithTag(CHECKIN_BUTTON_TAG).performClick()
            val request = requireNotNull(shadowOf(activity.get()).lastRequestedPermission)
            val repository = PlaceRepository(context)
            val db = PersonalHubDatabase.get(context)
            runBlocking { repository.recordManualCheckIn(place.uuid, System.currentTimeMillis() - 5_000) }
            compose.waitUntil(5_000) { vm.state.value.checkIn.activeVisit?.placeUuid == place.uuid }
            val jobs = vm.viewModelScope.coroutineContext.job.children
            val started = compose.runOnIdle {
                val existing = jobs.toSet()
                check(activity.get().activityResultRegistry.dispatchResult(
                    request.requestCode, request.requestedPermissions.associateWith { true },
                ))
                jobs.filter { it !in existing }
            }
            compose.waitUntil(5_000) { compose.runOnIdle { started.all { it.isCompleted } } }
            assertEquals(place.uuid, runBlocking { repository.activeVisitEvent()?.placeId })
            assertEquals(1, runBlocking { db.placeDao().listEvents().size })
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h800dp")
    fun activeVisitPrecedesSearchAndOpensHistoryEvenWhenFilteredOut() {
        val start = System.currentTimeMillis() - 600_000L
        runBlocking { PlaceRepository(context).recordManualCheckIn(place.uuid, start) }
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces {
            val since = context.getString(R.string.checkin_since_format, HubTimeFormat.time(start))
            waitForText(since)
            val summary = compose.onNode(hasText(since) and hasText(place.nickname))
            val manual = compose.onNodeWithTag("places-manual-check-in")
            val checkout = compose.onNodeWithTag(CHECKIN_BUTTON_TAG)
            val search = compose.onNodeWithTag("places-live-search")
            summary.assertIsDisplayed()
            manual.assertIsDisplayed().assertIsEnabled()
            checkout.assertIsDisplayed().assertIsEnabled().assertTextEquals(context.getString(R.string.checkout_button))
            val header = summary.fetchSemanticsNode().boundsInRoot
            val field = search.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            for (action in listOf(manual, checkout)) {
                val button = action.fetchSemanticsNode().boundsInRoot
                assertTrue(header.bottom <= button.top && button.bottom <= field.top)
            }
            val count = compose.onNodeWithTag("places-count")
            waitForText("2 places")
            count.assertTextEquals("2 places")
            search.performTextReplacement(otherPlace.nickname)
            waitForText("1 place")
            count.assertTextEquals("1 place")
            summary.assertIsDisplayed()
            checkout.assertIsEnabled()
            compose.onNodeWithTag("places-open-visits").performClick()
            waitForText(context.getString(R.string.places_in_progress))
            compose.onNodeWithTag("places-live-search").assertDoesNotExist()
            compose.onNodeWithText(place.nickname).assertIsDisplayed()
        }
    }

    @Test fun aFailedCheckoutKeepsTheVisitOpenAndCanBeRetried() {
        val repository = PlaceRepository(context)
        val db = PersonalHubDatabase.get(context)
        val dao = db.placeDao()
        val checkIn = runBlocking {
            repository.recordManualCheckIn(place.uuid, System.currentTimeMillis() - 5_000)
            requireNotNull(repository.activeVisitEvent())
        }
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER reject_fixture_checkout BEFORE INSERT ON place_events
            WHEN NEW.event_type = 'CHECK_OUT'
            BEGIN SELECT RAISE(ABORT, 'Fixture checkout rejected'); END
            """.trimIndent(),
        )
        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces {
            val button = compose.onNodeWithTag(CHECKIN_BUTTON_TAG)
            val checkout = context.getString(R.string.checkout_button)
            waitForText(checkout)
            button.performClick()
            waitForText(context.getString(R.string.checkin_action_failed))
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag(CHECKIN_BUTTON_TAG) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(checkIn, runBlocking { repository.activeVisitEvent() })
            assertEquals(1, runBlocking { dao.listEvents().size })

            sqlite.execSQL("DROP TRIGGER reject_fixture_checkout")
            button.performClick()
            waitForText(context.getString(R.string.checkin_not_checked_in))
            val events = runBlocking { dao.listEvents() }
            assertEquals(2, events.size)
            assertEquals(setOf(checkIn.sessionUuid), events.map { it.sessionUuid }.toSet())
        }
    }

    @Test fun aConflictingNewPlaceDraftCanBeSavedWithoutCheckingIn() {
        val location = LocationSample(55.67, 12.56, 4.0)
        activityWithVisitLocation(location).usePlaces { activity ->
            startCheckIn(activity.get())
            val name = "Draft from unmatched location"
            val nickname = context.getString(R.string.nickname)
            waitForEditor(nickname)
            compose.onNode(textField(nickname)).performTextReplacement(name)
            val notes = "Retain the draft notes"
            compose.onNode(textField(context.getString(R.string.notes))).performScrollTo().performTextReplacement(notes)

            val repository = PlaceRepository(context)
            val dao = PersonalHubDatabase.get(context).placeDao()
            val active = runBlocking {
                repository.recordManualCheckIn(place.uuid, System.currentTimeMillis() - 5_000)
                requireNotNull(repository.activeVisitEvent())
            }
            compose.onNodeWithText(context.getString(R.string.save)).performClick()
            waitForText(context.getString(R.string.place_save_checkin_overlap))
            compose.onNode(textField(name)).assertExists()
            compose.onNode(textField(notes)).assertExists()
            assertEquals(listOf(active), runBlocking { dao.listEvents() })
            assertEquals(2, runBlocking { dao.listPlaces().size })

            compose.onNodeWithText(context.getString(R.string.place_save_without_checkin)).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isEmpty() }
            val saved = runBlocking { dao.listPlaces().single { it.nickname == name } }
            assertEquals(notes, saved.notes)
            assertEquals(location.latitude, saved.lat)
            assertEquals(location.longitude, saved.lon)
            assertEquals(null, saved.firstCheckInAtPlace)
            assertEquals(listOf(active), runBlocking { dao.listEvents() })
        }
    }

    @Test fun selectingAnAmbiguousPlaceReportsAnOverlapWithoutEndingTheOpenVisit() {
        val location = LocationSample(55.67, 12.56, 4.0)
        val dao = PersonalHubDatabase.get(context).placeDao()
        runBlocking {
            dao.upsertPlace(place.copy(lat = location.latitude, lon = location.longitude))
            dao.upsertPlace(otherPlace.copy(lat = location.latitude, lon = location.longitude))
        }
        activityWithVisitLocation(location).usePlaces { activity ->
            startCheckIn(activity.get())
            waitForText(context.getString(R.string.checkin_choose_place))
            val repository = PlaceRepository(context)
            val active = runBlocking {
                repository.recordManualCheckIn(place.uuid, System.currentTimeMillis() - 5_000)
                requireNotNull(repository.activeVisitEvent())
            }

            compose.onNodeWithText(otherPlace.nickname, substring = true).performClick()
            waitForText(context.getString(R.string.checkin_overlap))
            compose.onNodeWithTag("places-checkin-choices").assertDoesNotExist()
            assertEquals(listOf(active), runBlocking { dao.listEvents() })
            assertEquals(0, runBlocking { dao.listLinksForBackup().size })
        }
    }

    @Test fun aLinkedRunningTimerDoesNotHideThePrimaryCheckout() {
        val now = System.currentTimeMillis()
        val timer = HubEntitySummary(
            ref = HubEntityRef("timer", "session", "d872275c-a0d5-429b-88bc-0a429791c61c"),
            label = "Linked timer fixture",
            attributes = mapOf("start_ms" to (now - 1_000).toString()),
        )
        val adapter = object : HubEntityAdapter {
            override val moduleId = timer.ref.moduleId
            override val entityKind = timer.ref.entityKind
            override val capabilities = emptySet<String>()
            override suspend fun exists(canonicalId: String) = canonicalId == timer.ref.canonicalId
            override suspend fun lifecycle(canonicalId: String) = HubEntityLifecycle.ACTIVE
            override suspend fun summaries(canonicalIds: Set<String>) =
                mapOf(timer.ref.canonicalId to timer).filterKeys { it in canonicalIds }
            override suspend fun search(query: String, limit: Int) = emptyList<HubEntitySummary>()
            override suspend fun openTarget(canonicalId: String) = null
        }
        val database = PersonalHubDatabase.get(context)
        val dao = database.placeDao()
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO sessions (id, title, start_ms, created_at_ms, updated_at_ms, canonical_id) VALUES (?,?,?,?,?,?)",
            arrayOf<Any>(123L, timer.label, now - 1_000, now, now, timer.ref.canonicalId),
        )
        runBlocking {
            HubContextRuntime.initialize(context, listOf(adapter, PlacesHubAdapter(context)))
            HubContextRuntime.saveTimerLinks(123, emptySet(), otherPlace.uuid)
            assertEquals(otherPlace.uuid, HubContextRuntime.temporalFacts().single().placeId)
            PlaceRepository(context).recordManualCheckIn(place.uuid, now - 5_000)
        }

        Robolectric.buildActivity(MainActivity::class.java).setup().usePlaces { activity ->
            waitForText(context.getString(R.string.checkout_button))
            val vm = compose.runOnIdle { ViewModelProvider(activity.get())[LuoghiHomeViewModel::class.java] }
            assertEquals(place.uuid, vm.state.value.checkIn.activeVisit?.placeUuid)
            assertEquals(true, vm.state.value.visits.any { it.placeId == otherPlace.uuid && it.endedAt == null })

            compose.onNodeWithTag(CHECKIN_BUTTON_TAG).performClick()
            waitForText(context.getString(R.string.checkin_not_checked_in))
            assertEquals(listOf(place.uuid, place.uuid), runBlocking { dao.listEvents().map { it.placeId } })
            assertEquals(otherPlace.uuid, runBlocking { HubContextRuntime.temporalFacts().single().placeId })
        }
    }

    private fun trackViewModel(activity: MainActivity) {
        viewModelJob = ViewModelProvider(activity)[LuoghiHomeViewModel::class.java].viewModelScope.coroutineContext.job
    }

    private fun ActivityController<MainActivity>.usePlaces(block: (ActivityController<MainActivity>) -> Unit) {
        use { activity ->
            compose.runOnIdle { trackViewModel(activity.get()) }
            block(activity)
        }
    }

    private fun activityWithVisitLocation(sample: LocationSample) =
        Robolectric.buildActivity(MainActivity::class.java).create().also { controller ->
            val location = object : LocationSource {
                override suspend fun currentLocation() = sample
            }
            val factory = viewModelFactory { initializer { LuoghiHomeViewModel(LuoghiAppContainer(context), location) } }
            ViewModelProvider(controller.get(), factory)[LuoghiHomeViewModel::class.java]
            controller.start().postCreate(null).resume().visible()
        }

    private fun startCheckIn(activity: MainActivity) {
        val vm = compose.runOnIdle { ViewModelProvider(activity)[LuoghiHomeViewModel::class.java] }
        compose.waitUntil(5_000) { compose.runOnIdle { vm.state.value.dataLoaded } }
        compose.runOnIdle { vm.onPrimaryCheckAction(displayedVisit = null, hasLocationPermission = true) }
    }

    private fun saveAndWaitForEditorToClose() {
        compose.onNodeWithText(context.getString(R.string.save)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isEmpty() }
    }

    private fun editIntent(target: PlaceEntity) = Intent(context, MainActivity::class.java)
        .setAction(Intent.ACTION_EDIT)
        .setData(Uri.parse("personalhub://module/places?placeId=${target.uuid}"))

    private fun textField(text: String) = hasSetTextAction() and hasText(text)

    private fun waitForEditor(fieldText: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("place-editor")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(textField(fieldText)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }
}
