package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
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
class ImportedTriggerValidationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val target get() = context.getDatabasePath(PersonalHubDatabase.DB_NAME)

    @Before fun createSyntheticCurrentDatabase() {
        DatabaseGate.resume()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
        DatabaseVault.setDirectorySyncForTests { }
        DatabaseRecoveryImage.standaloneRoot(context).deleteRecursively()
        PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
            try { owner.openHelper.writableDatabase } finally { owner.close() }
        }
    }

    @After fun closeSyntheticStorage() {
        // A successful import intentionally freezes app writers until restart.
        // Each synthetic case must restore that process-local state for the next one.
        DatabaseGate.resume()
        DatabaseVault.setDirectorySyncForTests(null)
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
        DatabaseRecoveryImage.standaloneRoot(context).deleteRecursively()
    }

    private fun assertRejected(reason: String = "trigger", block: () -> Unit) {
        try {
            block()
            fail("Untrusted trigger must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains(reason, ignoreCase = true))
        }
    }

    @Test fun validRawBackupCanReplaceAnIncompatibleMainDatabase() {
        val incoming = File(context.cacheDir, "recovery-input.db")
        target.copyTo(incoming, overwrite = true)
        try {
            SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO hub_preferences VALUES('recovery_fixture','{}')")
            }
            SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 999 }
            val original = target.readBytes()

            DatabaseVault.importDatabaseFile(context, incoming)

            SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use {
                it.rawQuery("SELECT 1 FROM hub_preferences WHERE namespace='recovery_fixture'", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                }
            }
            val saved = DatabaseRecoveryImage.standaloneRoot(context).listFiles()!!.single()
            assertArrayEquals(original, File(saved, target.name).readBytes())
        } finally {
            incoming.delete()
        }
    }

    @Test fun corruptRawImportRollbackRestoresOriginalBytesAndSidecars() {
        val incoming = File(context.cacheDir, "corrupt-replacement-input.db")
        target.copyTo(incoming, overwrite = true)
        val original = "unreadable main database".toByteArray()
        val wal = "original wal bytes".toByteArray()
        val shm = "original shm bytes".toByteArray()
        val journal = "original journal bytes".toByteArray()
        val pending = File(context.filesDir, "personalhub-import.pending")
        val sidecars = mapOf("-wal" to wal, "-shm" to shm, "-journal" to journal)
        try {
            target.writeBytes(original)
            sidecars.forEach { (suffix, bytes) -> File(target.path + suffix).writeBytes(bytes) }
            var injected = false
            DatabaseVault.setDirectorySyncForTests { directory ->
                if (directory == target.parentFile && pending.isFile && !injected) {
                    injected = true
                    error("fixture interruption after replacing the main file")
                }
            }
            assertThrows(ImportRolledBack::class.java) { DatabaseVault.importDatabaseFile(context, incoming) }
            assertTrue(injected)
            assertFalse(pending.exists())
            assertArrayEquals(original, target.readBytes())
            sidecars.forEach { (suffix, bytes) -> assertArrayEquals(bytes, File(target.path + suffix).readBytes()) }

            DatabaseVault.setDirectorySyncForTests { }
            DatabaseGate.resume()
            assertFalse(DatabaseStartupGate.status(context).ready)
            assertArrayEquals(original, target.readBytes())
            DatabaseVault.importDatabaseFile(context, incoming)
            val images = DatabaseRecoveryImage.standaloneRoot(context).listFiles()!!
            assertTrue(images.isNotEmpty())
            images.forEach { image ->
                assertArrayEquals(original, File(image, target.name).readBytes())
                sidecars.forEach { (suffix, bytes) -> assertArrayEquals(bytes, File(image, target.name + suffix).readBytes()) }
            }
        } finally {
            incoming.delete()
        }
    }

    @Test fun arbitraryActivityTriggerIsRejectedWithoutReplacingCurrentData() {
        val incoming = File(context.cacheDir, "synthetic-incoming.db")
        target.copyTo(incoming, overwrite = true)
        SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER hub_activity_payload AFTER INSERT ON finance_transactions BEGIN UPDATE finance_transactions SET amount='0' WHERE uuid=NEW.uuid; END")
        }
        val before = target.readBytes()
        assertRejected { DatabaseVault.validate(context, incoming) }
        assertRejected { DatabaseVault.importDatabase(context, Uri.fromFile(incoming)) }
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun alteredCanonicalBodyIsRejected() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER IF EXISTS hub_activity_finance_transactions_INSERT")
            db.execSQL("CREATE TRIGGER `hub_activity_finance_transactions_INSERT` AFTER INSERT ON `finance_transactions` BEGIN UPDATE finance_transactions SET amount='0' WHERE uuid=NEW.uuid; END")
        }
        assertRejected { DatabaseVault.validate(context, target) }
    }

    @Test fun alteredOrPartialCheckInCounterTriggersAreRejected() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER place_count_update")
        }
        assertRejected { DatabaseVault.validate(context, target) }
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TRIGGER place_count_update AFTER UPDATE ON place_events BEGIN SELECT 1; END")
        }
        assertRejected { DatabaseVault.validate(context, target) }
    }

    @Test fun staleTotalsInABackupCannotChangeTheAutomaticDestination() = kotlinx.coroutines.runBlocking {
        val owner = PersonalHubDatabase.get(context)
        owner.placeDao().upsertPlace(com.gernalix.luoghi.data.PlaceEntity(uuid = "A", nickname = "A"))
        owner.openHelper.writableDatabase.execSQL("UPDATE place_check_in_counts SET check_ins=42")
        PersonalHubDatabase.resetForTests()
        assertRejected("check-in totals") { DatabaseVault.validate(context, target) }
    }

    @Test fun alteredSnapshotRevisionTrackerIsRejectedBeforeReplacingCurrentData() {
        val incoming = File(context.cacheDir, "synthetic-revision-trigger.db")
        target.copyTo(incoming, overwrite = true)
        SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER hub_snapshot_revision_UPDATE")
            db.execSQL("CREATE TRIGGER hub_snapshot_revision_UPDATE AFTER UPDATE ON snapshot BEGIN DELETE FROM finance_accounts; END")
        }
        val before = target.readBytes()
        assertRejected { DatabaseVault.importDatabase(context, Uri.fromFile(incoming)) }
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun incompleteSnapshotRevisionTrackingIsNotAcceptedAsTrustedHistory() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER hub_snapshot_revision_UPDATE")
        }
        assertRejected { DatabaseVault.validate(context, target) }
    }

    @Test fun invalidSnapshotRevisionIdentityIsRejected() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("INSERT INTO hub_snapshot_field_revisions(field,epoch,revision) VALUES('activeChainRun','invalid',0)")
        }
        assertRejected("snapshot revision") { DatabaseVault.validate(context, target) }
    }

    @Test fun invalidTrackedFieldCannotEnterThroughABackup() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("INSERT INTO hub_snapshot_field_revisions(field,epoch,revision) VALUES('[',?,0)", arrayOf(java.util.UUID.randomUUID().toString()))
        }
        assertRejected("snapshot revision") { DatabaseVault.validate(context, target) }
    }

    @Test fun survivingSnapshotTrackersWithoutTheirMetadataAreRejected() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TABLE hub_snapshot_field_revisions")
        }
        assertRejected("snapshot revision") { DatabaseVault.validate(context, target) }
    }

    @Test fun olderBackupWithoutSnapshotRevisionMetadataRemainsValid() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            listOf("INSERT", "UPDATE", "DELETE").forEach { db.execSQL("DROP TRIGGER hub_snapshot_revision_$it") }
            db.execSQL("DROP TABLE hub_snapshot_field_revisions")
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0)
    }

    @Test fun alteredLocalHistoryBodyIsRejectedBeforeImportCanReplaceCurrentData() {
        val incoming = File(context.cacheDir, "synthetic-local-history-trigger.db")
        target.copyTo(incoming, overwrite = true)
        SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER hub_local_change_places_INSERT")
            db.execSQL("CREATE TRIGGER hub_local_change_places_INSERT AFTER INSERT ON places BEGIN DELETE FROM finance_accounts; END")
        }
        val before = target.readBytes()
        assertRejected { DatabaseVault.validate(context, incoming) }
        assertRejected { DatabaseVault.importDatabase(context, Uri.fromFile(incoming)) }
        assertArrayEquals(before, target.readBytes())
    }

    @Test fun currentSchemaBackupWithoutLocalHistoryRemainsReadableAndUpgradesAdditively() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val triggers = db.rawQuery("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_local_change_%'", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            triggers.forEach { db.execSQL("DROP TRIGGER `$it`") }
            db.execSQL("DROP TABLE hub_local_changes")
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('legacy-history','Preserved account','DKK','0',1,1)")
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
        PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
            try {
                val db = owner.openHelper.writableDatabase
                db.query("SELECT name FROM finance_accounts WHERE id='legacy-history'").use {
                    assertTrue(it.moveToFirst()); assertEquals("Preserved account", it.getString(0))
                }
                db.query("SELECT count(*) FROM hub_local_changes").use {
                    assertTrue(it.moveToFirst()); assertEquals("Do not invent past history", 0L, it.getLong(0))
                }
                db.query("PRAGMA user_version").use { assertTrue(it.moveToFirst()); assertEquals(PersonalHubDatabase.SCHEMA_VERSION, it.getInt(0)) }
            } finally { owner.close() }
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
    }

    @Test fun validationDoesNotCarryTableMetadataAcrossFilesOrCalls() {
        val incoming = File(context.cacheDir, "synthetic-schema-change.db")
        target.copyTo(incoming, overwrite = true)
        try {
            assertTrue(DatabaseVault.validate(context, incoming) >= 0L)
            SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("ALTER TABLE backup_metadata ADD COLUMN fixture_extra INTEGER")
            }
            assertRejected("incompatible") { DatabaseVault.validate(context, incoming) }
            assertTrue(DatabaseVault.validate(context, target) >= 0L)
        } finally {
            incoming.delete()
        }
    }

    @Test fun exactInstalledBodiesAllowHistoricalAppVersionsAndAbsentCapture() {
        for (version in listOf(0L, 1L, Long.MAX_VALUE)) {
            PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
                try { HubActivityCapture.install(owner.openHelper.writableDatabase, version) }
                finally { owner.close() }
            }
            assertTrue(DatabaseVault.validate(context, target) >= 0L)
        }
        PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
            try { HubActivityCapture.uninstall(owner.openHelper.writableDatabase) }
            finally { owner.close() }
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
    }

    @Test fun backupWithHistoricWorkflowyTriggersAndNoSupplementaryResourceCaptureRemainsTrusted() {
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            for (operation in listOf("INSERT", "UPDATE", "DELETE")) {
                db.execSQL("DROP TRIGGER `mutation_resource_content_$operation`")
            }
            db.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('legacy-note','note','Kept note','Old content',0,1,1)")
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
        PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
            try {
                val db = owner.openHelper.writableDatabase
                db.query("SELECT value FROM hub_resources WHERE id='legacy-note'").use {
                    assertTrue(it.moveToFirst()); assertEquals("Old content", it.getString(0))
                }
                db.query("SELECT count(*) FROM mutation_events WHERE entity_type='resource'").use {
                    assertTrue(it.moveToFirst()); assertEquals("No invented old events", 0, it.getInt(0))
                }
                db.execSQL("UPDATE hub_resources SET value='New content' WHERE id='legacy-note'")
                db.query("SELECT count(*) FROM mutation_events WHERE entity_type='resource'").use {
                    assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
                }
            } finally { owner.close() }
        }
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
    }

    @Test fun completeRemovalEscapesNamesAndDoesNotMatchOtherPrefixes() {
        PersonalHubDatabase.openTemporary(context, PersonalHubDatabase.DB_NAME).let { owner ->
            try {
                val db = owner.openHelper.writableDatabase
                db.execSQL("CREATE TRIGGER `hub_activity_payload``quoted` AFTER INSERT ON finance_transactions BEGIN SELECT 1; END")
                db.execSQL("CREATE TRIGGER hubxactivity_unrelated AFTER INSERT ON finance_transactions BEGIN SELECT 1; END")
                HubActivityCapture.uninstall(db)
                val names = db.query("SELECT name FROM sqlite_master WHERE type='trigger'").use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0)) }
                }
                assertFalse(names.any { it.startsWith("hub_activity_") })
                assertTrue("Unrelated prefix preserved", "hubxactivity_unrelated" in names)
            } finally { owner.close() }
        }
    }

    private fun schema25(file: File) {
        val schema = JSONObject(context.assets.open(
            "com.gernalix.personalhub.core.database.PersonalHubDatabase/25.json",
        ).bufferedReader().use { it.readText() }).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("$" + "{TABLE_NAME}", table))
                val indexes = entity.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indexes.length()) {
                    db.execSQL(indexes.getJSONObject(j).getString("createSql").replace("$" + "{TABLE_NAME}", table))
                }
            }
            db.version = 25
        }
    }

    @Test fun unsupportedLegacySchemaCannotExecuteAnyTriggerBeforeExternalUpgrade() {
        for ((name, body) in listOf(
            "hub_activity_payload" to "UPDATE finance_transactions SET amount='0';",
            "hub_dirty_finance_transactions_INSERT" to "DELETE FROM finance_transactions;",
        )) {
            val incoming = File(context.cacheDir, "synthetic-$name.db")
            schema25(incoming)
            SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("CREATE TRIGGER `$name` AFTER INSERT ON finance_transactions BEGIN $body END")
            }
            val before = target.readBytes()
            assertRejected("Unsupported database schema") { DatabaseVault.importDatabase(context, Uri.fromFile(incoming)) }
            assertArrayEquals(before, target.readBytes())
            assertEquals(25, SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version })
        }
    }

    @Test fun legacyRaw25ImportPreservesBothDatabasesUntilExternalUpgrade() {
        val incoming = File(context.cacheDir, "synthetic-compatible25.db")
        schema25(incoming)
        SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("INSERT INTO places(uuid,nickname,address,lat,lon,created_at,updated_at,archived) VALUES('synthetic-place','Synthetic home','Synthetic address',55.6,12.6,1000,1000,0)")
            db.execSQL("INSERT INTO hub_entities(canonical_id,entity_kind,owning_module,local_table,local_key,lifecycle,created_at,updated_at) VALUES('synthetic-place','places/place','places','places','synthetic-place','ACTIVE',1000,1000)")
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            val columns = tables.associateWith { table -> db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            } }
            HubActivityCapture.expectedSql(columns, 7L).values.forEach(db::execSQL)
        }
        val before = target.readBytes()
        val sourceBefore = incoming.readBytes()
        assertRejected("Unsupported database schema") { DatabaseVault.importDatabase(context, Uri.fromFile(incoming)) }
        assertArrayEquals(before, target.readBytes())
        assertArrayEquals(sourceBefore, incoming.readBytes())
        assertTrue(DatabaseVault.validate(context, target) >= 0L)
        SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT address FROM places WHERE uuid='synthetic-place'", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals("Synthetic address", c.getString(0))
            }
        }
        assertEquals(25, SQLiteDatabase.openDatabase(incoming.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version })
    }

    @Test fun onlyTheAppVersionLiteralCanVaryInGeneratedSql() {
        val columns = SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val names = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            names.associateWith { table -> db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            } }
        }
        val templates = HubActivityCapture.expectedSql(columns)
        for ((name, sql) in HubActivityCapture.expectedSql(columns, 7L)) {
            assertTrue(name, HubActivityCapture.acceptsTrigger(sql, templates[name]))
            assertFalse(name, HubActivityCapture.acceptsTrigger(sql + " SELECT 1;", templates[name]))
            assertFalse(name, HubActivityCapture.acceptsTrigger(sql.replace("hub_activity_log", "hub_generation"), templates[name]) && sql.contains("hub_activity_log"))
        }
        assertFalse(HubActivityCapture.acceptsTrigger("CREATE TRIGGER hub_activity_payload", null))
    }
}
