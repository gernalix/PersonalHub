package com.example.multitimetracker.widget

import android.content.Context
import android.view.LayoutInflater
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.multitimetracker.R
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerWidgetRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val old = intArrayOf(31, 32)
    private val new = intArrayOf(32, 33)

    @Before fun setup() {
        clearFixture()
        profile("personal")
    }

    @After fun clearFixture() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        for (name in listOf("personalhub_profiles", "quick_task_widget_prefs",
            "quick_event_widget_prefs", "widget_installation_identity")) {
            context.getSharedPreferences(name, 0).edit().clear().commit()
        }
    }

    @Test fun initialEventViewIsNotBlankWhileAndroidWaitsForTheProvider() {
        val view = LayoutInflater.from(context).inflate(R.layout.widget_quick_event, null)
        assertTrue(view.findViewById<TextView>(R.id.widgetQuickEventLabel).text.isNotBlank())
    }

    @Test fun legacyTemplateAndMacroSurviveRestoreWithoutCrossingProfiles() {
        context.getSharedPreferences("quick_event_widget_prefs", 0).edit()
            .putString("profile_31", "personal").putString("target_31", "template:42")
            .putString("profile_32", "work").putString("target_32", "macro:42").commit()
        val provider = QuickEventWidgetProvider()
        repeat(2) { provider.onRestored(context, old, new) }
        assertNull(QuickEventWidgetPrefs.read(context, 31))
        assertEquals(QuickEventTarget.Template(42), QuickEventWidgetPrefs.read(context, 32))
        assertNull(QuickEventWidgetPrefs.read(context, 33))
        profile("work")
        assertNull(QuickEventWidgetPrefs.read(context, 32))
        assertEquals(QuickEventTarget.Macro(42), QuickEventWidgetPrefs.read(context, 33))
        provider.onDeleted(context, intArrayOf(33))
        assertNull(QuickEventWidgetPrefs.read(context, 33))
        profile("personal")
        assertEquals(QuickEventTarget.Template(42), QuickEventWidgetPrefs.read(context, 32))
    }

    @Test fun deletingARestoredWidgetKeepsAnUnopenedProfilesLegacyMacro() {
        val legacy = context.getSharedPreferences("quick_event_widget_prefs", 0)
        legacy.edit().putString("profile_31", "personal").putString("target_31", "template:1")
            .putString("profile_32", "work").putString("target_32", "macro:2").commit()
        val provider = QuickEventWidgetProvider()
        provider.onRestored(context, old, new)
        repeat(2) { provider.onDeleted(context, intArrayOf(32)) }
        assertNull(QuickEventWidgetPrefs.read(context, 32))
        assertFalse(legacy.contains("target_31"))
        profile("work")
        assertEquals(QuickEventTarget.Macro(2), QuickEventWidgetPrefs.read(context, 33))
        assertNull(QuickEventWidgetPrefs.read(context, 32))
    }

    @Test fun sessionOwnerSurvivesUpdateDuplicateRestoreAndDelayedProfileMigration() {
        context.getSharedPreferences("quick_task_widget_prefs", 0).edit()
            .putString("profile_31", "work").putString("profile_32", "personal").commit()
        val provider = QuickSessionWidgetProvider()
        repeat(2) {
            provider.onRestored(context, old, new)
            new.forEach { id -> QuickSessionWidgetPrefs.register(context, id) }
        }
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 31))
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 32))
        assertTrue(QuickSessionWidgetPrefs.canRun(context, 33))
        profile("work")
        assertTrue(QuickSessionWidgetPrefs.canRun(context, 32))
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 33))
        provider.onDeleted(context, intArrayOf(32))
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 32))
    }

    @Test fun repeatedSessionRefreshDoesNotReassignExistingWidgets() {
        QuickSessionWidgetPrefs.register(context, 31)
        profile("work")
        QuickSessionWidgetPrefs.register(context, 31)
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 31))
        QuickSessionWidgetPrefs.register(context, 32)
        QuickSessionWidgetProvider().onRestored(context, old, new)
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 32))
        assertTrue(QuickSessionWidgetPrefs.canRun(context, 33))
        profile("personal")
        assertTrue(QuickSessionWidgetPrefs.canRun(context, 32))
        assertFalse(QuickSessionWidgetPrefs.canRun(context, 33))
    }

    private fun profile(id: String) {
        val profiles = JSONArray().put(JSONObject().put("id", "personal").put("name", "Personal"))
            .put(JSONObject().put("id", "work").put("name", "Work"))
        context.getSharedPreferences("personalhub_profiles", 0).edit()
            .putString("profiles_json", profiles.toString()).putString("active_profile", id).commit()
    }
}
