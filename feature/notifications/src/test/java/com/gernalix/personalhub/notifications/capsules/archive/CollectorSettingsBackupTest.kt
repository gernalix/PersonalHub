package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectorSettingsBackupTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val legacy get() = context.getSharedPreferences("notification_status", 0)
    private lateinit var store: ArchiveStore
    private val files = mutableListOf<File>()

    @Before fun reset() {
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        legacy.edit().clear().commit()
        store = ArchiveStore(context)
    }
    @After fun cleanup() {
        store.close()
        files.forEach { it.delete() }
        context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore").delete()
        legacy.edit().clear().commit()
    }
    private fun snapshot(): File = File.createTempFile("collector-qa-", ".sqlite", context.cacheDir)
        .also { files += it; check(it.delete()); store.backupSnapshot(it) }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    private fun edit(file: File, block: (SQLiteDatabase) -> Unit) =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)

    @Test fun legacyChoiceMigratesOnceWithoutConnectionErrorsOrGrantState() {
        legacy.edit().putBoolean("continuity_enabled", false).putBoolean("connected", true)
            .putBoolean("capture_error", true).putString("token", "fixture-not-a-secret").commit()
        val before = legacy.all.toMap()
        assertFalse(store.continuityEnabled())
        store.readableDatabase.rawQuery("SELECT * FROM collector_settings", null).use {
            assertEquals(listOf("id", "continuity_enabled"), it.columnNames.toList())
            assertEquals(1, it.count)
        }
        assertEquals(before, legacy.all)
        legacy.edit().putBoolean("continuity_enabled", true).commit()
        store.close(); store = ArchiveStore(context)
        assertFalse(store.continuityEnabled())
    }

    @Test fun changedChoiceDirtiesBackupButNoopDoesNot() {
        assertTrue(store.continuityEnabled())
        val before = store.backupRevision()
        store.setContinuityEnabled(false)
        assertEquals(before + 1, store.backupRevision())
        store.setContinuityEnabled(false)
        assertEquals(before + 1, store.backupRevision())
        store.setContinuityEnabled(true)
        assertEquals(before + 2, store.backupRevision())
    }

    @Test fun restoreRecoversChoiceAndLeavesCurrentDeviceDiagnosticsUntouched() {
        store.setContinuityEnabled(false)
        val backup = snapshot()
        val source = hash(backup)
        store.setContinuityEnabled(true)
        legacy.edit().putBoolean("connected", true).putBoolean("continuity_error", true)
            .putBoolean("continuity_enabled", true).commit()
        val local = legacy.all.toMap()
        val revision = store.backupRevision()
        store.validateRestoreSnapshot(backup)
        assertTrue(store.continuityEnabled())
        backup.inputStream().use { store.restoreSnapshot(it) }
        assertFalse(store.continuityEnabled())
        assertTrue(store.backupRevision() > revision)
        assertEquals(local, legacy.all)
        assertEquals(source, hash(backup))
        assertEquals(2, store.readableDatabase.version)
    }

    @Test fun oldBackupWithoutChoiceKeepsCurrentCanonicalChoiceAndSourceBytes() {
        val backup = snapshot()
        edit(backup) { it.execSQL("DROP TABLE collector_settings") }
        val source = hash(backup)
        store.setContinuityEnabled(false)
        legacy.edit().putBoolean("continuity_enabled", true).commit()
        val revision = store.backupRevision()
        store.validateRestoreSnapshot(backup)
        assertEquals(source, hash(backup))
        assertEquals(revision, store.backupRevision())
        backup.inputStream().use { store.restoreSnapshot(it) }
        assertFalse(store.continuityEnabled())
        assertEquals(source, hash(backup))
    }

    @Test fun invalidLargeBooleanFailsBeforeReplacingLiveArchive() {
        val backup = snapshot()
        edit(backup) {
            it.execSQL("PRAGMA ignore_check_constraints=ON")
            it.execSQL("UPDATE collector_settings SET continuity_enabled=4294967296 WHERE id=1")
        }
        val source = hash(backup)
        val revision = store.backupRevision()
        assertThrows(Exception::class.java) { store.validateRestoreSnapshot(backup) }
        assertThrows(Exception::class.java) { backup.inputStream().use { store.restoreSnapshot(it) } }
        assertTrue(store.continuityEnabled())
        assertEquals(revision, store.backupRevision())
        assertEquals(source, hash(backup))
    }

    @Test fun existingEmptySettingsAreRejectedRatherThanReseeded() {
        val backup = snapshot()
        edit(backup) { it.execSQL("DELETE FROM collector_settings") }
        assertThrows(Exception::class.java) { store.validateRestoreSnapshot(backup) }
        assertTrue(store.continuityEnabled())
    }

    @Test fun upgradingOldLiveArchiveDirtiesRevisionWithoutChangingLegacyPreferences() {
        val before = store.backupRevision()
        store.writableDatabase.execSQL("DROP TABLE collector_settings")
        store.close()
        legacy.edit().putBoolean("continuity_enabled", false).commit()
        store = ArchiveStore(context)
        assertFalse(store.continuityEnabled())
        assertTrue(store.backupRevision() > before)
        assertFalse(legacy.getBoolean("continuity_enabled", true))
    }
}
