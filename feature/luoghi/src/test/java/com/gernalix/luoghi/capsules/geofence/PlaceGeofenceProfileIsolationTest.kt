package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceGeofenceProfileIsolationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val profiles get() = context.getSharedPreferences("personalhub_profiles", Context.MODE_PRIVATE)

    @Before
    fun selectWorkProfile() {
        val profiles = JSONArray()
            .put(JSONObject().put("id", "personal").put("name", "Personal"))
            .put(JSONObject().put("id", "work").put("name", "Work"))
        this.profiles.edit()
            .putString("profiles_json", profiles.toString())
            .putString("active_profile", "work")
            .commit()
    }

    @After
    fun closeDatabase() = PersonalHubDatabase.resetForTests()

    @Test
    fun missingProviderAllowsRetirementWithoutFakingRemoval() = runBlocking {
        assertFalse(hasGeofenceProvider(context.packageManager))
        val health = GeofenceRegistrationHealth(context)
        health.record("work", PlaceGeofenceResult.Success, 1, 1)
        PlaceGeofenceRegistrar(context, PersonalHubDatabase.get(context).placeDao()).removeGeofences()
        assertNull(health.read("work"))
        val row = GeofenceDiagnosticJournal.page(context, "work", "coverage", 0L,
            Long.MAX_VALUE, null, null, 10).getJSONArray("rows").getJSONObject(0)
        assertFalse(row.getBoolean("acknowledged"))
        assertEquals("PROVIDER_ABSENT", row.getString("reason"))
    }

    @Test
    fun disabledProviderIsStillInstalled() {
        val info = android.content.pm.PackageInfo().apply {
            packageName = "com.google.android.gms"
            applicationInfo = android.content.pm.ApplicationInfo().apply {
                packageName = "com.google.android.gms"
                enabled = false
            }
        }
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(info)
        assertTrue(hasGeofenceProvider(context.packageManager))
    }

    @Test
    fun platformTransitionCannotCrossProfile() {
        val personal = Intent().putExtra(PlaceGeofenceRegistrar.PROFILE_ID, "personal")
        val work = Intent().putExtra(PlaceGeofenceRegistrar.PROFILE_ID, "work")
        assertFalse(PlaceGeofenceReceiver.isForActiveProfile(context, personal))
        assertTrue(PlaceGeofenceReceiver.isForActiveProfile(context, work))
    }

    @Test
    fun delayedPlatformErrorCannotInvalidateTheNewProfilesRegistration() {
        val health = GeofenceRegistrationHealth(context)
        health.record("work", PlaceGeofenceResult.Success, 10, 10)
        PlaceGeofenceRegistrar.onPlatformReset(context, "personal", 1000)
        assertEquals(GeofenceHealthState.REGISTERED, health.read("work")?.state)
        assertEquals(10, health.read("work")?.monitored)
        assertNull(health.read("personal"))
    }

    @Test
    fun delayedMissingFixCannotCopyTheNewProfilesPlaceNameIntoTheOldJournal() = runBlocking {
        val dao = PersonalHubDatabase.get(context).placeDao()
        dao.upsertPlace(PlaceEntity(uuid = "shared-id", nickname = "Synthetic work-only place", lat = 0.0, lon = 0.0))
        val now = System.currentTimeMillis()
        val ids = listOf("shared-id")
        PlaceGeofenceReceiver.recordMissingFix(context, "personal", ids, PlaceGeofenceTransition.ENTER, now)
        PlaceGeofenceReceiver.recordMissingFix(context, "work", ids, PlaceGeofenceTransition.ENTER, now)
        val row = transitions("work").getJSONObject(0)
        assertEquals("Synthetic work-only place", row.getString("place_name"))
        assertEquals("MISSING_FIX", row.getString("outcome"))

        assertTrue(profiles.edit().putString("active_profile", "personal").commit())
        assertEquals(0, transitions("personal").length())
    }

    private fun transitions(profile: String): JSONArray = GeofenceDiagnosticJournal.page(
        context, profile, "transition", 0L, Long.MAX_VALUE, null, null, 10,
    ).getJSONArray("rows")
}
