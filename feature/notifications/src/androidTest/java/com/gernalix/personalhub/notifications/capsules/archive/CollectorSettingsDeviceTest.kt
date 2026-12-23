package com.gernalix.personalhub.notifications.capsules.archive

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CollectorSettingsDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val legacy get() = context.getSharedPreferences("notification_status", 0)
    private lateinit var store: ArchiveStore
    private val snapshots = mutableListOf<File>()
    private var owned = false

    @Before fun isolatedEmulatorOnly() {
        check(context.packageName == "com.gernalix.personalhub.notifications.test")
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        owned = true
        store = ArchiveStore.get(context)
        store.close()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        legacy.edit().clear().commit()
    }
    @After fun cleanup() { if (owned) {
        store.close()
        snapshots.forEach { it.delete() }
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore").delete()
        legacy.edit().clear().commit()
    } }
    private fun snapshot() = File.createTempFile("collector-device-", ".sqlite", context.cacheDir).also {
        snapshots += it; check(it.delete()); store.backupSnapshot(it)
    }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()

    @Test fun oldBackupRetainsCanonicalChoiceAndCurrentDeviceStatus() {
        legacy.edit().putBoolean("continuity_enabled", false).putBoolean("connected", true).commit()
        assertFalse(store.continuityEnabled())
        val source = snapshot()
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE collector_settings")
        }
        val bytes = hash(source)
        legacy.edit().putBoolean("continuity_enabled", true).putBoolean("continuity_error", true).commit()
        val local = legacy.all.toMap()
        val revision = store.backupRevision()
        NotificationsArchiveBackup.validateRestore(context, source)
        assertEquals(revision, store.backupRevision())
        NotificationsArchiveBackup.withRestoreLock(context) { NotificationsArchiveBackup.restoreSnapshot(context, source) }
        assertFalse(store.continuityEnabled())
        assertEquals(bytes, hash(source))
        assertEquals(local, legacy.all)
        assertTrue(store.backupRevision() > revision)
    }

    @Test fun invalidChoiceIsRejectedWithoutReplacingLiveData() {
        store.setContinuityEnabled(false)
        val source = snapshot()
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("PRAGMA ignore_check_constraints=ON")
            it.execSQL("UPDATE collector_settings SET continuity_enabled=4294967296")
        }
        val bytes = hash(source)
        val revision = store.backupRevision()
        assertThrows(Exception::class.java) { NotificationsArchiveBackup.validateRestore(context, source) }
        assertThrows(Exception::class.java) { NotificationsArchiveBackup.restoreSnapshot(context, source) }
        assertFalse(store.continuityEnabled())
        assertEquals(bytes, hash(source))
        assertEquals(revision, store.backupRevision())
    }
}
