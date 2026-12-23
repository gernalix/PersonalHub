package com.gernalix.personalhub.workflowydays

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.gernalix.personalhub.capsules.settings.prepareProfileBackupSnapshot
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import org.json.JSONObject
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.*
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkflowyDaysBackupTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val transport get() = context.getSharedPreferences("workflowy_days_sync", Context.MODE_PRIVATE)
    private val choices get() = DatabasePreferences(context, "workflowy_days_sync")
    private val additionalLegacyStores = listOf("home_layout", "workflowy_integration", "sostanze_ui",
        "sostanze_random_alerts", "random_timer_runs", "soldi_view_v2", "soldi_receipt_product_aliases", "quick_event_widget_prefs",
        "quick_task_widget_prefs", "substances_widget_prefs", "widget_installation_identity", "soldi_receipt_import")
    private val date = LocalDate.of(2026, 9, 7)
    private val first = WorkflowyDay(date, "11111111-1111-1111-1111-111111111111")
    private val second = WorkflowyDay(date, "22222222-2222-2222-2222-222222222222")
    private val url = "https://example.test/private-feed"

    @Before fun setup() {
        directorySync { }
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.deleteDatabase("workflowy_days.db")
        transport.edit().clear().commit()
        additionalLegacyStores.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        HubAutoExport.resetSchedulerForTests()
    }

    @After fun cleanup() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.deleteDatabase("workflowy_days.db")
        transport.edit().clear().commit()
        additionalLegacyStores.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        HubAutoExport.resetSchedulerForTests()
        directorySync(null)
    }

    private fun directorySync(sync: ((File) -> Unit)?) {
        // Existing core test seam; host cannot fsync directories through Android Os.
        DatabaseVault::class.java.getDeclaredMethod(
            "setDirectorySyncForTests\$database", kotlin.jvm.functions.Function1::class.java,
        ).invoke(DatabaseVault, sync)
    }

    private fun legacyIndex(vararg days: WorkflowyDay): ByteArray {
        context.openOrCreateDatabase("workflowy_days.db", 0, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS workflowy_days(date TEXT,node_id TEXT,PRIMARY KEY(date,node_id))")
            days.forEach { db.execSQL("INSERT INTO workflowy_days VALUES(?,?)", arrayOf(it.date.toString(), it.nodeId)) }
        }
        return context.getDatabasePath("workflowy_days.db").readBytes()
    }

    @Test fun legacyIndexIsAcquiredOnceAndSourceBytesArePreserved() {
        val source = legacyIndex(first, second)
        WorkflowyDaysSync.prepareBackup(context)
        assertEquals(listOf(first, second), WorkflowyDaysStore.findAll(context, date))
        assertNull(WorkflowyDaysStore.find(context, date))
        assertArrayEquals(source, context.getDatabasePath("workflowy_days.db").readBytes())
        WorkflowyDaysStore.replaceAll(context, listOf(second))
        WorkflowyDaysSync.prepareBackup(context)
        assertEquals(listOf(second), WorkflowyDaysStore.findAll(context, date))
        assertArrayEquals(source, context.getDatabasePath("workflowy_days.db").readBytes())
    }

    @Test fun intentionallyEmptyIndexDoesNotImportStaleLegacyRows() {
        WorkflowyDaysStore.replaceAll(context, emptyList())
        legacyIndex(first)
        WorkflowyDaysSync.prepareBackup(context)
        assertTrue(WorkflowyDaysStore.findAll(context, date).isEmpty())
    }

    @Test fun databaseRestoreIncludesIndexAndChoiceButLeavesTransportOnDevice() {
        transport.edit().putBoolean("enabled", true).putString("feed_url", url).commit()
        WorkflowyDaysStore.replaceAll(context, listOf(first))
        WorkflowyDaysSync.prepareBackup(context)
        assertEquals(setOf("enabled"), choices.all.keys)
        val backup = DatabaseVault.backupCurrent(context)
        try {
            WorkflowyDaysStore.replaceAll(context, listOf(second))
            assertEquals(listOf(second), WorkflowyDaysStore.findAll(context, date))
            choices.edit().putBoolean("enabled", false).commit()
            transport.edit().putBoolean("enabled", false).putString("feed_url", "https://example.test/device-endpoint")
                .putString("status", "retry").putString("etag", "device-tag").commit()
            DatabaseVault.importDatabaseFile(context, backup)
            DatabaseGate.resume()
            assertTrue(WorkflowyDaysSync.enabled(context))
            assertEquals(listOf(first), WorkflowyDaysStore.findAll(context, date))
            assertEquals("https://example.test/device-endpoint", transport.getString("feed_url", null))
            assertEquals("device-tag", transport.getString("etag", null))
            assertEquals("retry", WorkflowyDaysSync.status(context))
            assertEquals(setOf("enabled"), choices.all.keys)
        } finally { backup.delete() }
    }

    private fun enableDownload() {
        WorkflowyIntegrationSettings.setEnabled(context, true)
        choices.edit().putBoolean("enabled", true).commit()
        transport.edit().putString("feed_url", url).commit()
    }

    @Test fun staleDownloadCannotWriteAnotherProfileEndpointOrDisabledChoice() {
        enableDownload()
        WorkflowyDaysStore.replaceAll(context, listOf(first))
        val profile = DatabaseProfiles.activeProfileId(context)
        assertFalse(WorkflowyDaysSync.applyDownloadedDays(context, "different-profile", url, listOf(second), "new"))
        assertFalse(WorkflowyDaysSync.applyDownloadedDays(context, profile, url + "/changed", listOf(second), "new"))
        choices.edit().putBoolean("enabled", false).commit()
        assertFalse(WorkflowyDaysSync.applyDownloadedDays(context, profile, url, listOf(second), "new"))
        assertEquals(listOf(first), WorkflowyDaysStore.findAll(context, date))
        assertFalse(transport.contains("etag"))
    }

    @Test fun transportEtagIsRejectedAfterRestoringDifferentIndexAndRemovedWhenAbsent() {
        enableDownload()
        val profile = DatabaseProfiles.activeProfileId(context)
        assertTrue(WorkflowyDaysSync.applyDownloadedDays(context, profile, url, listOf(first), "first-tag"))
        assertEquals("first-tag", WorkflowyDaysSync.conditionalEtag(context))
        val backup = DatabaseVault.backupCurrent(context)
        try {
            assertTrue(WorkflowyDaysSync.applyDownloadedDays(context, profile, url, listOf(second), "second-tag"))
            assertEquals("second-tag", WorkflowyDaysSync.conditionalEtag(context))
            DatabaseVault.importDatabaseFile(context, backup)
            DatabaseGate.resume()
            assertNull(WorkflowyDaysSync.conditionalEtag(context))
            assertTrue(WorkflowyDaysSync.applyDownloadedDays(context, profile, url, listOf(first), null))
            assertFalse(transport.contains("etag"))
        } finally { backup.delete() }
    }

    @Test fun otherProfileDoesNotAcquirePersonalLegacyIndex() {
        val source = legacyIndex(first)
        val original = DatabaseProfiles.activeProfileId(context)
        val other = DatabaseProfiles.create(context, "Other", DatabaseProfileInitMode.EMPTY)
        try {
            assertTrue(DatabaseProfiles.switch(context, other.id))
            simulateRestart()
            WorkflowyDaysSync.prepareBackup(context)
            assertTrue(WorkflowyDaysStore.findAll(context, date).isEmpty())
            WorkflowyDaysStore.replaceAll(context, listOf(second))
            assertEquals(listOf(second), WorkflowyDaysStore.findAll(context, date))
            assertTrue(DatabaseProfiles.switch(context, original))
            simulateRestart()
            assertEquals(listOf(first), WorkflowyDaysStore.findAll(context, date))
            assertArrayEquals(source, context.getDatabasePath("workflowy_days.db").readBytes())
        } finally {
            DatabaseProfiles.switch(context, original)
            simulateRestart()
            DatabaseProfiles.delete(context, other.id)
        }
    }

    @Test fun bundleAcquiresLegacyPersonalDataWhileAnotherProfileStaysActive() {
        val legacyBytes = legacyIndex(first)
        transport.edit().putBoolean("enabled", true).putString("feed_url", url).commit()
        context.getSharedPreferences("home_layout", 0).edit().putBoolean("compact", true).commit()
        context.getSharedPreferences("workflowy_integration", 0).edit()
            .putBoolean("enabled", true).putString("target", "legacy-target").putBoolean("has_api_key", true).commit()
        context.getSharedPreferences("sostanze_ui", 0).edit().putString("last_tab", "stock").commit()
        context.getSharedPreferences("sostanze_random_alerts", 0).edit().putStringSet("ids", setOf("111"))
            .putBoolean("111.enabled", true).putInt("111.count", 2).commit()
        context.getSharedPreferences("random_timer_runs", 0).edit().putStringSet("ids", setOf("12"))
            .putInt("target_12", 10).putString("excluded", "device-only").commit()
        context.getSharedPreferences("soldi_view_v2", 0).edit().putBoolean("daily_balance", true)
            .putBoolean("excluded", true).commit()
        context.getSharedPreferences("soldi_receipt_import", 0).edit()
            .putBoolean("chatgpt_enrichment_enabled", true).putString("excluded", "device-only").commit()
        context.getSharedPreferences("soldi_receipt_product_aliases", 0).edit()
            .putString("alias:example", "33333333-3333-3333-3333-333333333333").putString("excluded", "device-only").commit()
        val original = DatabaseProfiles.activeProfileId(context)
        val other = DatabaseProfiles.create(context, "Active other", DatabaseProfileInitMode.EMPTY)
        context.getSharedPreferences("quick_event_widget_prefs", 0).edit()
            .putString("target_301", "template:71").putString("profile_301", original)
            .putString("target_302", "macro:35").putString("profile_302", other.id).commit()
        context.getSharedPreferences("quick_task_widget_prefs", 0).edit()
            .putString("profile_401", original).putString("profile_402", other.id).commit()
        context.getSharedPreferences("substances_widget_prefs", 0).edit()
            .putLong("substance_701", 42L).putString("profile_701", original).putLong("substance_702", 84L).commit()
        context.getSharedPreferences("widget_installation_identity", 0).edit()
            .putString("id", "fixture-installation")
            .putString("changes.quick_event.fixture-installation", "[{\"old\":[301,302],\"new\":[330,331]}]")
            .putString("changes.sostanze.fixture-installation", "[{\"old\":[701,702],\"new\":[711,712]}]").commit()
        val widgetSources = listOf("quick_event_widget_prefs", "quick_task_widget_prefs", "substances_widget_prefs", "widget_installation_identity")
        val widgetsBefore = widgetSources.associateWith { context.getSharedPreferences(it, 0).all.toMap() }
        try {
            assertTrue(DatabaseProfiles.switch(context, other.id))
            simulateRestart()
            WorkflowyDaysStore.replaceAll(context, listOf(second))
            choices.edit().putBoolean("enabled", false).commit()
            WorkflowyIntegrationSettings.setEnabled(context, false)
            DatabasePreferences(context, "home_layout").edit().putBoolean("compact", false).commit()
            val inactive = File(context.filesDir, "database-profiles/$original/${PersonalHubDatabase.DB_NAME}")
            assertNull(namespace(inactive, "workflowy_days_index"))
            val before = inactive.readBytes()
            val registry = context.getSharedPreferences("personalhub_profiles", 0).all.toMap()
            val generation = DatabaseVault.currentGeneration(context)
            HubAutoExport.registerPreparation { error("Bundle must not run live migrations") }
            HubAutoExport.registerSnapshotPreparation { app, snapshot ->
                assertEquals(other.id, DatabaseProfiles.activeProfileId(app))
                prepareProfileBackupSnapshot(app, snapshot)
            }
            val zip = DatabaseVault.prepareDatabaseBundle(context)
            try {
                DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { bundle ->
                    assertEquals(other.id, bundle.metadata.activeProfileId)
                    val personal = bundle.members.getValue("profiles/$original.db")
                    assertEquals(1, namespace(personal, "soldi_receipt_import")!!.length())
                    assertTrue(namespace(personal, "soldi_receipt_import")!!.getBoolean("chatgpt_enrichment_enabled"))
                    assertTrue(namespace(personal, "home_layout")!!.getBoolean("compact"))
                    assertTrue(namespace(personal, "workflowy_days_sync")!!.getBoolean("enabled"))
                    assertEquals("legacy-target", namespace(personal, "workflowy_integration")!!.getString("target"))
                    assertFalse(namespace(personal, "workflowy_integration")!!.has("has_api_key"))
                    val days = org.json.JSONArray(namespace(personal, "workflowy_days_index")!!.getString("rows"))
                    assertEquals(first.nodeId, days.getJSONArray(0).getString(1))
                    assertEquals("stock", namespace(personal, "sostanze_ui")!!.getString("last_tab"))
                    assertTrue(namespace(personal, "sostanze_random_alerts")!!.getBoolean("111.enabled"))
                    assertEquals(10, namespace(personal, "random_timer_runs")!!.getInt("target_12"))
                    assertFalse(namespace(personal, "random_timer_runs")!!.has("excluded"))
                    assertTrue(namespace(personal, "soldi_view_v2")!!.getBoolean("daily_balance"))
                    assertFalse(namespace(personal, "soldi_view_v2")!!.has("excluded"))
                    assertEquals(1, namespace(personal, "soldi_receipt_product_aliases")!!.length())
                    val active = bundle.members.getValue("profiles/${other.id}.db")
                    assertEquals(1, namespace(active, "soldi_receipt_import")!!.length())
                    assertTrue(namespace(active, "soldi_receipt_import")!!.getBoolean("chatgpt_enrichment_enabled"))
                    assertFalse(namespace(active, "home_layout")!!.getBoolean("compact"))
                    assertFalse(namespace(active, "workflowy_days_sync")!!.getBoolean("enabled"))
                    assertEquals(0, namespace(active, "sostanze_random_alerts")!!.length())
                    assertEquals(0, namespace(active, "random_timer_runs")!!.length())
                    fun widget(file: File, kind: String, profile: String) =
                        namespace(file, "widget_bindings.$kind.$profile.fixture-installation")!!
                    assertEquals("template:71", widget(personal, "quick_event", original).getString("id_330"))
                    assertFalse(widget(personal, "quick_event", original).has("id_331"))
                    assertEquals("macro:35", widget(active, "quick_event", other.id).getString("id_331"))
                    assertEquals(original, widget(personal, "quick_session", original).getString("id_401"))
                    assertEquals(other.id, widget(active, "quick_session", other.id).getString("id_402"))
                    assertEquals("42", widget(personal, "sostanze", original).getString("id_711"))
                    assertFalse(widget(personal, "sostanze", original).has("id_712"))
                    assertEquals("84", widget(active, "sostanze", other.id).getString("id_712"))
                    assertFalse(widget(active, "sostanze", other.id).has("id_711"))
                }
                assertEquals(registry, context.getSharedPreferences("personalhub_profiles", 0).all)
                assertEquals(generation, DatabaseVault.currentGeneration(context))
                assertEquals(listOf(second), WorkflowyDaysStore.findAll(context, date))
                assertFalse(WorkflowyDaysSync.enabled(context))
                assertArrayEquals(before, inactive.readBytes())
                assertEquals(widgetsBefore, widgetSources.associateWith { context.getSharedPreferences(it, 0).all.toMap() })
                assertTrue(DatabasePreferences(context, "widget_bindings.sostanze.${other.id}.fixture-installation").all.isEmpty())
                assertArrayEquals(legacyBytes, context.getDatabasePath("workflowy_days.db").readBytes())
            } finally { zip.delete() }
        } finally {
            DatabaseProfiles.switch(context, original)
            simulateRestart()
            DatabaseProfiles.delete(context, other.id)
            context.getSharedPreferences("home_layout", 0).edit().clear().commit()
            context.getSharedPreferences("workflowy_integration", 0).edit().clear().commit()
        }
    }

    private fun namespace(file: File, name: String): JSONObject? =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(name)).use {
                if (it.moveToFirst()) JSONObject(it.getString(0)) else null
            }
        }

    private fun simulateRestart() {
        PersonalHubDatabase.resetForTests()
        DatabaseGate.resume()
    }

    @Test fun restoredEnabledChoiceCanBeTurnedOffWithoutLocalEndpoint() {
        androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        choices.edit().putBoolean("enabled", true).commit()
        WorkflowyDaysStore.replaceAll(context, listOf(first))
        WorkflowyDaysSync.setEnabled(context, false)
        assertFalse(WorkflowyDaysSync.enabled(context))
        assertEquals(listOf(first), WorkflowyDaysStore.findAll(context, date))
    }
}
