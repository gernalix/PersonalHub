package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryImport
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import com.gernalix.personalhub.core.database.capsules.backup.BackupFileProtection
import com.gernalix.personalhub.core.database.capsules.backup.BackupProtectionMode
import kage.crypto.mlkem.MlKem768X25519Identity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArchivedHistoryImportTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun historicalMergePreservesRecentWritesAndExistingUndoAndIsIdempotent() = withDatabases { live, archive ->
        val target = live.openHelper.writableDatabase
        target.execSQL("CREATE TABLE qa_domain(value TEXT NOT NULL)")
        target.execSQL("INSERT INTO qa_domain VALUES('latest-local-edit')")
        add(live, "existing", undo = "live-undo")
        add(live, "written-after-export", time = 55L)
        add(archive, "existing", undo = "stale-undo")
        add(archive, "missing")
        val source = archive.openHelper.writableDatabase
        source.execSQL("CREATE TABLE qa_domain(value TEXT NOT NULL)")
        source.execSQL("INSERT INTO qa_domain VALUES('older-export-value')")
        addPayload(source, "existing")
        addPayload(source, "missing")
        SQLiteDatabase.openDatabase(requireNotNull(source.path), null, SQLiteDatabase.OPEN_READONLY).use { input ->
            val before = generation(target)
            assertEquals(2, ArchivedHistoryImport.mergeArchive(target, input))
            assertEquals("latest-local-edit", scalar(target, "SELECT value FROM qa_domain"))
            assertEquals("live-undo", scalar(target, "SELECT reverted_by FROM hub_git_history_index WHERE id='existing'"))
            assertEquals("55", scalar(target, "SELECT occurred_at FROM hub_git_history_index WHERE id='written-after-export'"))
            assertEquals("missing", ArchivedHistoryStore.event(target, "missing")?.getString("event_id"))
            check(generation(target) > before)
            val after = generation(target)
            assertEquals(0, ArchivedHistoryImport.mergeArchive(target, input))
            assertEquals(after, generation(target))
        }
    }

    @Test
    fun conflictInLaterEntryRollsBackEarlierArchiveWrites() = withDatabases { live, archive ->
        add(live, "z-conflict", time = 55L)
        add(archive, "a-first")
        add(archive, "z-conflict")
        val source = archive.openHelper.writableDatabase
        addPayload(source, "a-first")
        addPayload(source, "z-conflict")
        SQLiteDatabase.openDatabase(requireNotNull(source.path), null, SQLiteDatabase.OPEN_READONLY).use { input ->
            val target = live.openHelper.writableDatabase
            val before = generation(target)
            val error = assertThrows(IllegalArgumentException::class.java) { ArchivedHistoryImport.mergeArchive(target, input) }
            assertEquals("History identity conflicts with the active profile", error.message)
            assertEquals("0", scalar(target, "SELECT count(*) FROM hub_git_history_index WHERE id='a-first'"))
            assertNull(ArchivedHistoryStore.event(target, "a-first"))
            assertEquals("55", scalar(target, "SELECT occurred_at FROM hub_git_history_index WHERE id='z-conflict'"))
            assertEquals(before, generation(target))
        }
    }

    @Test
    fun encryptedSourceIsAuthenticatedBeforeMergingIntoTheActiveProfile() = withDatabases { _, archive ->
        add(archive, "encrypted-fixture")
        val source = archive.openHelper.writableDatabase
        addPayload(source, "encrypted-fixture")
        source.execSQL("CREATE TABLE personalhub_backup_profile(id TEXT NOT NULL,name TEXT NOT NULL)")
        source.execSQL("INSERT INTO personalhub_backup_profile VALUES(?,?)", arrayOf(DatabaseProfiles.activeProfileId(context), "QA"))
        val inputFile = File(requireNotNull(source.path))
        source.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
            check(it.moveToFirst() && it.getInt(0) == 0)
        }
        val key = MlKem768X25519Identity.new()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val target = PersonalHubDatabase.get(context).openHelper.writableDatabase
            val before = generation(target)
            inputFile.inputStream().use { input ->
                BackupFileProtection.prepare(context, input, BackupProtectionMode.ENCRYPTED, key.recipient().encodeToString())
            }.use { encrypted ->
                val uri = Uri.fromFile(encrypted.file)
                assertTrue(ArchivedHistoryImport.requiresRecoveryKey(context, uri))
                assertThrows(IOException::class.java) {
                    ArchivedHistoryImport.merge(context, uri, MlKem768X25519Identity.new().encodeToString())
                }
                assertEquals(before, generation(target))
                assertNull(ArchivedHistoryStore.event(target, "encrypted-fixture"))
                assertEquals(1, ArchivedHistoryImport.merge(context, uri, key.encodeToString()))
                assertEquals("encrypted-fixture", ArchivedHistoryStore.event(target, "encrypted-fixture")?.getString("event_id"))
            }
            assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("history-import-") })
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    private fun withDatabases(test: (PersonalHubDatabase, PersonalHubDatabase) -> Unit) {
        val files = List(2) { File(context.cacheDir, "archive-merge-${UUID.randomUUID()}.db") }
        try {
            val live = PersonalHubDatabase.openStaging(context, files[0].absolutePath)
            try {
                val archive = PersonalHubDatabase.openStaging(context, files[1].absolutePath)
                try { test(live, archive) } finally { archive.close() }
            } finally { live.close() }
        } finally {
            files.forEach(SQLiteDatabase::deleteDatabase)
        }
    }

    private fun add(database: PersonalHubDatabase, id: String, time: Long = 1L, undo: String? = null) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO hub_git_history_index(id,occurred_at,author,source,table_name,operation,row_key," +
                "changed_columns,history_path,commit_sha,reverted_by) VALUES(?,?,'qa','editor','places','UPDATE'," +
                "'aa','nickname','verified/path','sha',?)", arrayOf<Any?>(id, time, undo),
        )
    }

    private fun addPayload(db: SupportSQLiteDatabase, id: String) {
        val payload = JSONObject().put("format_version", 1).put("event_id", id).put("timestamp_ms", 1L)
            .put("table", "places").put("row_key", "aa").put("operation", "update")
            .put("before", JSONObject().put("nickname", "previous")).toString().toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
        db.execSQL("INSERT INTO hub_history_archived_events VALUES(?,?,?)", arrayOf(id, payload, hash))
    }

    private fun scalar(db: SupportSQLiteDatabase, query: String) = db.query(query).use {
        check(it.moveToFirst())
        it.getString(0)
    }

    private fun generation(db: SupportSQLiteDatabase) = scalar(db, "SELECT generation FROM hub_generation WHERE id=1").toLong()
}
