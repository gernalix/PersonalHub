package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.AuxiliaryDatabaseRestore
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreCoordinator
import com.gernalix.personalhub.core.database.capsules.backup.DatabaseBackupBundle
import com.gernalix.personalhub.notifications.api.NotificationsArchiveBackup
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArchiveRestorePreflightTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: ArchiveStore
    private lateinit var snapshot: File
    private val owner: AuxiliaryDatabaseRestore = NotificationsArchiveBackup
    private fun event(key: String) = JSONObject().put("package", "fixture.app").put("key", key)
        .put("text", key).put("captured", "2026-11-14T10:00:00Z")
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    @Before fun setup() {
        resetOwner()
        context.noBackupFilesDir.resolve("notifications.sqlite").delete()
        store = ArchiveStore.get(context)
        store.append(event("original"), "POSTED")
        snapshot = File(context.cacheDir, "restore-preflight-source.sqlite").also { it.delete() }
        store.backupSnapshot(snapshot)
    }
    @After fun cleanup() {
        resetOwner()
        if (::snapshot.isInitialized) snapshot.delete()
        context.noBackupFilesDir.resolve("notifications.sqlite.pre-restore").delete()
    }
    private fun resetOwner() {
        val field = ArchiveStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? ArchiveStore)?.close(); field.set(null, null)
    }
    private fun stages() = context.cacheDir.listFiles()?.filter { it.name.startsWith("notifications-preflight-") }?.map { it.name }?.toSet().orEmpty()

    @Test fun preflightPreservesSnapshotLiveEventsAndRevisionAndRestoreUsesSameOwner() {
        store.append(event("newer"), "POSTED")
        val revision = store.backupRevision()
        val source = hash(snapshot)
        val stages = stages()
        owner.validateRestore(context, snapshot)
        assertEquals(source, hash(snapshot)); assertEquals(stages, stages())
        assertEquals(2, store.query().size); assertEquals(revision, store.backupRevision())
        owner.withRestoreLock(context) { owner.restoreSnapshot(context, snapshot) }
        assertEquals(listOf("original"), store.query().map { it.snapshot.getString("text") })
        assertTrue(store.backupRevision() > revision)
    }

    @Test fun additiveLegacyValidationDoesNotRewriteTheSuppliedFile() {
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DROP TABLE visual_assets") }
        val source = hash(snapshot)
        owner.validateRestore(context, snapshot)
        assertEquals(source, hash(snapshot))
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT name FROM sqlite_master WHERE name='visual_assets'", null).use { assertFalse(it.moveToFirst()) }
        }
        assertEquals(1, store.query().size)
    }

    @Test fun coordinatedCommitKeepsTheActualArchivePreimageAndRestoresItsBackup() {
        val recovery = context.noBackupFilesDir.resolve("bundle-restore")
        // Directory fsync is not implemented by the Android OS shim on the host.
        val vault = DatabaseVault::class.java
        val directorySync = vault.declaredMethods.single { it.name.startsWith("setDirectorySyncForTests") }
        val noOp: (File) -> Unit = { }
        directorySync.invoke(DatabaseVault, noOp)
        try {
            NotificationsArchiveBackup.install()
            val zip = DatabaseVault.prepareDatabaseBundle(context)
            try {
                store.append(event("since-backup"), "POSTED")
                DatabaseBackupBundle.open(context, zip, 100_000_000, 20).use { bundle ->
                    var replacements = 0
                    val failingOwner = object : AuxiliaryDatabaseRestore by owner {
                        override fun restoreSnapshot(context: Context, snapshot: File) {
                            owner.restoreSnapshot(context, snapshot)
                            if (++replacements == 1) throw IOException("fixture failure after archive replacement")
                        }
                    }
                    assertThrows(IOException::class.java) { BundleRestoreCoordinator.restore(context, bundle, failingOwner) }
                    assertEquals(2, replacements)
                    assertFalse(BundleRestoreCoordinator.hasPending(context))
                    assertTrue(DatabaseVault.ensureStartupReady(context))
                    assertEquals(setOf("original", "since-backup"), store.query().map { it.snapshot.getString("text") }.toSet())
                    val rolledBack = recovery.listFiles()!!.single()
                    assertTrue(File(rolledBack, "receipt-rolled_back.json").isFile)
                    val rollbackPreimage = File(rolledBack, "before-archive.sqlite")
                    val rollbackHash = hash(rollbackPreimage)
                    BundleRestoreCoordinator.restore(context, bundle, owner)
                    val pending = File(recovery, "pending.json")
                    val journal = JSONObject(pending.readText())
                    assertEquals("committed", journal.getString("phase"))
                    val operation = File(recovery, journal.getString("operation"))
                    val preimage = File(operation, "before-archive.sqlite")
                    val storedHash = hash(preimage)
                    assertEquals(journal.getString("archiveHash"), storedHash.joinToString("") { "%02x".format(it.toInt() and 255) })
                    owner.validateRestore(context, preimage)
                    assertEquals(listOf("original"), store.query().map { it.snapshot.getString("text") })
                    PersonalHubDatabase.closeInstance()
                    BundleRestoreCoordinator.recover(context, owner)
                    assertFalse(pending.exists())
                    assertTrue(File(operation, "receipt-committed.json").isFile)
                    assertEquals(storedHash, hash(preimage))
                    assertEquals(rollbackHash, hash(rollbackPreimage))
                    SQLiteDatabase.openDatabase(preimage.path, null, SQLiteDatabase.OPEN_READONLY).use { previous ->
                        previous.rawQuery("SELECT nkey FROM events ORDER BY id", null).use { rows ->
                            assertEquals(listOf("original", "since-backup"), buildList {
                                while (rows.moveToNext()) add(rows.getString(0))
                            })
                        }
                    }
                }
            } finally {
                zip.delete()
            }
        } finally {
            DatabaseGate.resume()
            PersonalHubDatabase.closeInstance()
            HubAutoExport.registerAuxiliary(null)
            directorySync.invoke(DatabaseVault, null)
        }
    }

    @Test fun corruptImageAndInvalidDatabaseFailBeforeReplacementAndLeaveNoStages() {
        SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            val invalidPng = byteArrayOf(1, 2, 3)
            val digest = MessageDigest.getInstance("SHA-256").digest(invalidPng).joinToString("") { b -> "%02x".format(b.toInt() and 255) }
            it.execSQL("INSERT INTO visual_assets VALUES(?,?,3,1,1)", arrayOf(digest, invalidPng))
        }
        val stages = stages()
        val source = hash(snapshot)
        val revision = store.backupRevision()
        assertThrows(Exception::class.java) { owner.validateRestore(context, snapshot) }
        assertEquals(source, hash(snapshot)); assertEquals(stages, stages())
        val broken = File(context.cacheDir, "invalid-restore.sqlite").apply { writeText("not SQLite") }
        try { assertThrows(Exception::class.java) { owner.validateRestore(context, broken) } }
        finally { broken.delete() }
        assertEquals(1, store.query().size); assertEquals(revision, store.backupRevision())
        assertEquals(stages, stages())
    }

    @Test fun writerIsExcludedAcrossSeveralOwnerCallsAndLockIsReleasedOnFailure() {
        val executor = Executors.newSingleThreadExecutor()
        val attempting = CountDownLatch(1)
        var writer: java.util.concurrent.Future<Long>? = null
        try {
            assertThrows(IOException::class.java) {
                owner.withRestoreLock(context) {
                    assertTrue(Thread.holdsLock(store))
                    owner.validateRestore(context, snapshot)
                    writer = executor.submit<Long> { attempting.countDown(); store.append(event("after-lock"), "POSTED") }
                    assertTrue(attempting.await(5, TimeUnit.SECONDS))
                    assertThrows(TimeoutException::class.java) { writer!!.get(100, TimeUnit.MILLISECONDS) }
                    assertEquals(1, store.query().size)
                    throw IOException("fixture abort")
                }
            }
            assertTrue(writer!!.get(5, TimeUnit.SECONDS) > 0)
            assertEquals(2, store.query().size)
        } finally { executor.shutdownNow() }
    }
}
