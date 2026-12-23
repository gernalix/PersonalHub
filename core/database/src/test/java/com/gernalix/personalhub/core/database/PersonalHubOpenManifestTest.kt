package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalHubOpenManifestTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun retiringUploadTriggersKeepsQueuedHistoryAndOpaqueLegacyCredentialFile() {
        val tracking = com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        tracking.install(db, enqueueAll = false)
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('queued-old','Before update','DKK','0',1,1)")
        val queued = tracking.events(db).map { it.id }
        assertTrue(queued.isNotEmpty())
        val opaque = java.io.File(context.noBackupFilesDir, "git-data.enc")
        val fixture = byteArrayOf(1, 3, 5, 7)
        opaque.writeBytes(fixture)
        try {
            PersonalHubDatabase.resetForTests()
            val reopened = PersonalHubDatabase.get(context).openHelper.writableDatabase
            reopened.query("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_git_dirty_%'").use {
                assertTrue("Retired upload capture must not be reinstalled", !it.moveToFirst())
            }
            assertEquals(queued, tracking.events(reopened).map { it.id })
            val before = reopened.query("SELECT count(*) FROM hub_local_changes").use { it.moveToFirst(); it.getLong(0) }
            reopened.execSQL("UPDATE finance_accounts SET name='New local edit' WHERE id='queued-old'")
            assertEquals(queued, tracking.events(reopened).map { it.id })
            val after = reopened.query("SELECT count(*) FROM hub_local_changes").use { it.moveToFirst(); it.getLong(0) }
            assertTrue(after > before)
            org.junit.Assert.assertArrayEquals(fixture, opaque.readBytes())
        } finally { opaque.delete() }
    }

    @Test fun nonGitManifestCachesInstalledTriggersAndRepairsAChangedSchema() {
        val first = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val trigger = first.query(
            "SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_dirty_%' ORDER BY name LIMIT 1",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getString(0)
        }
        val prefs = context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE)
        val manifest = prefs.getString(PersonalHubDatabase.DB_NAME, null)
        assertNotNull(manifest)
        assertTrue(manifest!!.startsWith("v14-place-check-in-counts:"))
        assertTrue(manifest.contains(":local:"))

        val installedSchemaVersion = first.query("PRAGMA schema_version").use { it.moveToFirst(); it.getInt(0) }
        PersonalHubDatabase.resetForTests()
        val reopened = PersonalHubDatabase.get(context).openHelper.writableDatabase
        val reopenedSchemaVersion = reopened.query("PRAGMA schema_version").use { it.moveToFirst(); it.getInt(0) }
        assertEquals("Cached open must not invalidate SQLite connection schemas", installedSchemaVersion, reopenedSchemaVersion)
        assertEquals(manifest, prefs.getString(PersonalHubDatabase.DB_NAME, null))

        PersonalHubDatabase.resetForTests()
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER `$trigger`")
        }
        val repaired = PersonalHubDatabase.get(context).openHelper.writableDatabase
        repaired.query("SELECT name FROM sqlite_master WHERE type='trigger' AND name=?", arrayOf(trigger)).use {
            assertTrue(it.moveToFirst())
        }
    }

    @Test fun previousMatchingManifestInstallsPrescriptionCaptureWithoutInventingOldEvents() = kotlinx.coroutines.runBlocking {
        val owner = PersonalHubDatabase.get(context)
        val dao = owner.dao()
        val substance = dao.insertSubstance(com.gernalix.sostanze.data.SubstanceEntity(name = "Legacy prescription",
            canonicalName = "legacy prescription", type = "farmaco", stockCurrent = 20.0, stockUnit = "mg",
            dosePerIntake = 2.0, doseUnit = "mg", dailyFrequency = 1, startEpochDay = 20_000))
        val id = dao.insertPrescription(com.gernalix.sostanze.data.PrescriptionEntity(substanceId = substance,
            prescriptionEpochDay = 20_000, quantityPrescribed = 30.0, refillEveryMonths = 1,
            packageDoseCount = 30, remainingDoses = 17, doseMg = 2.0))
        val original = requireNotNull(dao.prescriptionById(id))
        val db = owner.openHelper.writableDatabase
        listOf("INSERT", "UPDATE", "DELETE").forEach { db.execSQL("DROP TRIGGER `mutation_prescriptions_$it`") }
        db.execSQL("DROP INDEX index_hub_history_records_prescriptions")
        db.execSQL("DELETE FROM mutation_events WHERE entity_type='prescription'")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        db.query("SELECT type,name,sql FROM sqlite_master WHERE type IN ('table','index','trigger') ORDER BY type,name").use { c ->
            while (c.moveToNext()) for (column in 0..2) {
                digest.update((c.getString(column) ?: "").toByteArray(Charsets.UTF_8)); digest.update(0)
            }
        }
        val fingerprint = digest.digest().joinToString("") { "%02x".format(it) }
        val prefs = context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE)
        val installed = requireNotNull(prefs.getString(PersonalHubDatabase.DB_NAME, null)).split(':')
        assertTrue(prefs.edit().putString(PersonalHubDatabase.DB_NAME,
            "v7-wordpulse-history:${installed[1]}:false:$fingerprint").commit())
        PersonalHubDatabase.resetForTests()
        val reopened = PersonalHubDatabase.get(context)
        assertEquals(original, reopened.dao().prescriptionById(id))
        val sql = reopened.openHelper.readableDatabase
        sql.query("SELECT name FROM sqlite_master WHERE type='index' AND name='index_hub_history_records_prescriptions'").use {
            assertTrue(it.moveToFirst())
        }
        sql.query("SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'mutation_prescriptions_%'").use {
            assertTrue(it.moveToFirst()); assertEquals(3, it.getInt(0))
        }
        val store = com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
        assertTrue(store.recent(sql).none { it.entityType == "prescription" })
        reopened.dao().updatePrescription(original.copy(remainingDoses = 16))
        val event = store.recent(sql).single { it.entityType == "prescription" }
        assertEquals("substances.prescription.updated", event.eventType)
        assertEquals(original.canonicalId, event.canonicalId)
    }

    @Test fun oldManifestInstallsGroupIndexOnceWithoutChangingRoomSchema() {
        PersonalHubDatabase.get(context).openHelper.writableDatabase
        val prefs = context.getSharedPreferences("hub_open_manifest", Context.MODE_PRIVATE)
        PersonalHubDatabase.resetForTests()
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP INDEX index_hub_git_history_group")
        }
        // An existing installation can have the same app version and a cached v3 manifest.
        prefs.edit().putString(PersonalHubDatabase.DB_NAME, "v3:cached-before-group-index").commit()
        val reopened = PersonalHubDatabase.get(context).openHelper.writableDatabase
        reopened.query("PRAGMA index_info(index_hub_git_history_group)").use { cursor ->
            val columns = buildList { while (cursor.moveToNext()) add(cursor.getString(2)) }
            assertEquals(listOf("group_id", "occurred_at", "id"), columns)
        }
        assertEquals(PersonalHubDatabase.SCHEMA_VERSION, reopened.version)
        val schemaVersion = reopened.query("PRAGMA schema_version").use { it.moveToFirst(); it.getInt(0) }
        PersonalHubDatabase.resetForTests()
        val cached = PersonalHubDatabase.get(context).openHelper.writableDatabase
        assertEquals(schemaVersion, cached.query("PRAGMA schema_version").use { it.moveToFirst(); it.getInt(0) })
    }
}
