package com.gernalix.personalhub.notifications.capsules.archive

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveRestoreDeviceTest {
    @Test fun ownerPreflightAndDurableReplacementKeepTheOriginalRecoveryArchive() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.personalhub.notifications.test")
        val store = ArchiveStore.get(context)
        store.close()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        val source = context.cacheDir.resolve("native-archive-source.sqlite").also { it.delete() }
        fun event(key: String) = JSONObject().put("package", "fixture.app").put("key", key)
            .put("text", key).put("captured", "2026-11-14T10:00:00Z")
        try {
            store.append(event("original"), "POSTED")
            store.setContinuityEnabled(false)
            store.backupSnapshot(source)
            store.append(event("newer"), "POSTED")
            store.setContinuityEnabled(true)
            val revision = store.backupRevision()
            NotificationsArchiveBackup.validateRestore(context, source)
            assertEquals(2, store.query().size)
            NotificationsArchiveBackup.withRestoreLock(context) {
                NotificationsArchiveBackup.restoreSnapshot(context, source)
            }
            assertEquals(listOf("original"), store.query().map { it.snapshot.getString("text") })
            assertFalse(store.continuityEnabled())
            assertTrue(store.backupRevision() > revision)
            val recovery = context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore")
            android.database.sqlite.SQLiteDatabase.openDatabase(recovery.path, null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT count(*) FROM events", null).use { assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0)) }
                assertTrue(CollectorSettings.enabled(db))
            }
        } finally {
            store.close(); source.delete()
            context.noBackupFilesDir.resolve("notifications.sqlite").delete()
            context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore").delete()
        }
    }
}
