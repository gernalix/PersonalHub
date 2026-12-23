package com.gernalix.personalhub.core.database

import android.app.Activity
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Robolectric
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseStartupGateTest {
    private lateinit var context: Context

    @Before fun setUp() {
        DatabaseVault.setDirectorySyncForTests { }
        context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = false)
    }

    @After fun tearDown() {
        DatabaseVault.setTransferHooksForTests(null)
        DatabaseVault.setDirectorySyncForTests(null)
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        DatabaseVault.preferences(context).edit().clear().commit()
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = false)
    }

    @Test fun abandonedFirstOpenIsRebuiltWithoutPublishingThePartialSchema() {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val stage = File(target.parentFile, "personalhub-first-open.tmp")
        stage.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(stage, null).use { partial ->
            partial.execSQL("CREATE TABLE interrupted_init (id INTEGER PRIMARY KEY)")
            partial.version = PersonalHubDatabase.SCHEMA_VERSION
        }
        val suffixes = listOf("-wal", "-shm", "-journal")
        suffixes.forEach { File(stage.path + it).writeText("incomplete") }

        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertFalse(stage.exists())
        suffixes.forEach { assertFalse(File(stage.path + it).exists()) }
        PersonalHubDatabase.closeInstance()
        DatabaseVault.validate(context, target)
        SQLiteDatabase.openDatabase(target.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT generation FROM hub_generation WHERE id=1", null).use { assertTrue(it.moveToFirst()) }
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE name='interrupted_init'", null).use { assertFalse(it.moveToFirst()) }
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name LIKE 'hub_dirty_%'", null)
                .use { assertTrue(it.moveToFirst()) }
        }
        assertTrue(DatabaseVault.ensureStartupReady(context))
    }

    @Test fun failureBeforeInitialPublicationLeavesNoLiveDatabaseAndCanRetry() {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        var observedReadyStage = false
        DatabaseVault.setTransferHooksForTests(object : DatabaseVault.TransferHooks {
            override fun beforeInitialDatabasePublish(stage: File) {
                DatabaseVault.validate(context, stage)
                observedReadyStage = !target.exists()
                error("Interrupted before publishing the new database")
            }
        })
        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertTrue(observedReadyStage)
        assertFalse(target.exists())
        DatabaseVault.setTransferHooksForTests(null)
        assertTrue(DatabaseVault.ensureStartupReady(context))
        DatabaseVault.validate(context, target)
    }

    @Test fun failureAfterInitialRenameLeavesACompleteDatabase() {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        DatabaseVault.setDirectorySyncForTests { error("Interrupted after rename") }

        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertTrue(target.isFile)
        DatabaseVault.validate(context, target)
        DatabaseVault.setDirectorySyncForTests { }
        assertTrue(DatabaseVault.ensureStartupReady(context))
    }

    @Test fun firstOpenCannotReplaceAFileThatArrivesDuringPreparation() {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val original = "unexpected database".toByteArray()
        DatabaseVault.setTransferHooksForTests(object : DatabaseVault.TransferHooks {
            override fun beforeInitialDatabasePublish(stage: File) {
                target.writeBytes(original)
            }
        })
        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertArrayEquals(original, target.readBytes())
    }

    @Test fun firstOpenPreservesOrphanedLiveSidecars() {
        val target = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        val wal = File(target.path + "-wal")
        wal.parentFile!!.mkdirs()
        wal.writeText("preserve for recovery")
        try {
            assertFalse(DatabaseVault.ensureStartupReady(context))
            assertFalse(target.exists())
            assertEquals("preserve for recovery", wal.readText())
        } finally {
            wal.delete()
        }
    }

    @Test fun validatedDatabaseOpensModuleWithoutPreparingScreen() {
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME).also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = PersonalHubDatabase.SCHEMA_VERSION }
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)

        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertFalse(DatabaseStartupGate.blockIfNotReady(activity))
    }

    @Test fun anUnexpectedSchemaChangeCannotReuseApplicationPreflight() {
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME).also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = 20 }
        DatabaseStartupGate.onApplicationStartupChecked(context, ready = true)

        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertTrue(DatabaseStartupGate.blockIfNotReady(activity))
    }

    @Test fun schema20IsBlockedBeforeRoomCanAttemptAnUpgrade() {
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME).also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = 20 }

        val status = DatabaseStartupGate.status(context)

        assertFalse(status.ready)
        assertEquals(20, status.currentVersion)
        assertEquals(PersonalHubDatabase.SCHEMA_VERSION, status.requiredVersion)
        assertTrue(status.reason.orEmpty().contains("20"))
        assertTrue(status.reason.orEmpty().contains(PersonalHubDatabase.SCHEMA_VERSION.toString()))
    }

    @Test fun cachedVaultValidationCannotApproveAReplacedIncompatibleDatabase() {
        val owner = PersonalHubDatabase.get(context)
        owner.openHelper.writableDatabase.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('guard-fixture','preserved')")
        assertTrue(DatabaseVault.ensureStartupReady(context))
        assertTrue(DatabaseVault.ensureStartupReady(context))
        PersonalHubDatabase.resetForTests()
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 999 }
        val before = file.readBytes()
        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertEquals(-1, DatabaseVault.preferences(context).getInt("startup_gate_schema", -1))
        val status = DatabaseStartupGate.status(context)
        assertFalse(status.ready)
        assertEquals(999, status.currentVersion)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun cachedVaultValidationDetectsMissingIndexWithTheSameUserVersion() {
        PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
            "INSERT INTO hub_preferences(namespace,json) VALUES('guard-fixture','preserved')",
        )
        assertTrue(DatabaseVault.ensureStartupReady(context))
        PersonalHubDatabase.closeInstance()
        val file = context.getDatabasePath(PersonalHubDatabase.DB_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP INDEX index_intake_events_timestamp_ms")
            assertEquals(PersonalHubDatabase.SCHEMA_VERSION, db.version)
        }
        val before = file.readBytes()

        assertFalse(DatabaseVault.ensureStartupReady(context))
        assertArrayEquals(before, file.readBytes())
    }
}
