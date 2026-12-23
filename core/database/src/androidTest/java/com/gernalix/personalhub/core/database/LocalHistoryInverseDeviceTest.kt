package com.gernalix.personalhub.core.database

import android.os.Build
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryInverse
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalInverseConflict
import com.gernalix.personalhub.core.database.capsules.history.LocalInverseResult
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** In-memory synthetic database in the library test APK; no physical/user-data target. */
@RunWith(AndroidJUnit4::class)
class LocalHistoryInverseDeviceTest {
    @Before fun requireIsolatedEmulator() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.gernalix.personalhub.core.database.test")
    }

    private fun withDatabase(name: String? = null, block: (SupportSQLiteDatabase) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onConfigure(db: SupportSQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE items(id TEXT PRIMARY KEY NOT NULL,label TEXT,photo BLOB)")
                        db.execSQL("CREATE TABLE children(id TEXT PRIMARY KEY NOT NULL,parent TEXT REFERENCES items(id) ON DELETE CASCADE)")
                        HubActivityCapture.createInternalTables(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade")
                }).build(),
        )
        if (name != null) helper.setWriteAheadLoggingEnabled(true)
        try {
            val db = helper.writableDatabase
            LocalHistoryStore.install(db)
            group(db, "seed")
            block(db)
        } finally { helper.close() }
    }

    private fun group(db: SupportSQLiteDatabase, group: String) = GitDataTracking.setEditContext(db, "user", "qa", null, group)
    private fun count(db: SupportSQLiteDatabase, table: String): Long = db.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); it.getLong(0) }
    private fun text(db: SupportSQLiteDatabase, sql: String): String? = db.query(sql).use { if (it.moveToFirst()) it.getString(0) else null }

    @Test fun replaceRestoresOriginalPhotoAndNulTextBeyondTheCursorWindow() = withDatabase { db ->
        val photo = ByteArray(3 * 1024 * 1024 + 9) { (it * 43).toByte() }
        val label = "Before\u0000after:é雪"
        db.execSQL("INSERT INTO items VALUES('photo',?,?)", arrayOf<Any>(label, photo))
        group(db, "replace")
        db.execSQL("INSERT OR REPLACE INTO items VALUES('photo','After',NULL)")
        assertEquals(listOf("DELETE", "INSERT"), LocalHistoryStore.byTransaction(db, "replace").map { it.operation })
        val result = LocalHistoryInverse.execute(db, "replace")
        assertTrue(result.toString(), result is LocalInverseResult.Verified && result.applied)
        assertEquals(label, text(db, "SELECT label FROM items"))
        var offset = 0
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        while (offset < photo.size) {
            val chunk = db.query("SELECT substr(photo,?,?) FROM items", arrayOf<Any>(offset + 1, 256 * 1024)).use {
                assertTrue(it.moveToFirst()); it.getBlob(0)
            }
            assertTrue(chunk.isNotEmpty())
            digest.update(chunk)
            offset += chunk.size
        }
        assertEquals(photo.size, offset)
        assertArrayEquals(java.security.MessageDigest.getInstance("SHA-256").digest(photo), digest.digest())
    }

    @Test fun uniqueReplacementCanRestoreTheEvictedPrimaryKey() = withDatabase { db ->
        db.execSQL("CREATE UNIQUE INDEX unique_label ON items(label)")
        db.execSQL("INSERT INTO items VALUES('old','Unique',NULL)")
        group(db, "replace")
        db.execSQL("INSERT OR REPLACE INTO items VALUES('new','Unique',NULL)")
        val result = LocalHistoryInverse.execute(db, "replace")
        assertTrue(result.toString(), result is LocalInverseResult.Verified && result.applied)
        assertEquals("old", text(db, "SELECT id FROM items"))
        assertEquals(1L, count(db, "items"))
    }

    @Test fun laterCascadeReferenceRollsBackBothRowsAndHistory() = withDatabase { db ->
        group(db, "create")
        db.execSQL("INSERT INTO items VALUES('parent','Parent',NULL)")
        group(db, "later")
        db.execSQL("INSERT INTO children VALUES('child','parent')")
        val history = count(db, LocalHistoryStore.TABLE)
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.UNEXPECTED_EFFECT), LocalHistoryInverse.execute(db, "create"))
        assertEquals(1L, count(db, "items")); assertEquals(1L, count(db, "children"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
    }

    @Test fun previewAndCancellationCannotCommitAPartialInverse() = withDatabase { db ->
        group(db, "create")
        db.execSQL("INSERT INTO items VALUES('a','A',NULL)")
        db.execSQL("INSERT INTO items VALUES('b','B',NULL)")
        val history = count(db, LocalHistoryStore.TABLE)
        val preview = LocalHistoryInverse.execute(db, "create", previewOnly = true)
        assertTrue(preview.toString(), preview is LocalInverseResult.Verified && !preview.applied)
        assertEquals(2L, count(db, "items")); assertEquals(history, count(db, LocalHistoryStore.TABLE))
        assertThrows(CancellationException::class.java) {
            LocalHistoryInverse.execute(db, "create", checkCancelled = {
                if (text(db, "SELECT id FROM items WHERE id='b'") == null) throw CancellationException("Synthetic cancellation")
            })
        }
        assertEquals(2L, count(db, "items")); assertEquals(history, count(db, LocalHistoryStore.TABLE))
        assertTrue(LocalHistoryStore.byTransaction(db, "create").all { it.revertedBy == null })
    }

    @Test fun committedInverseAndProvenanceSurviveAFileBackedWalReopen() {
        val name = "local-inverse-${java.util.UUID.randomUUID()}.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            withDatabase(name) { db ->
                assertEquals("wal", text(db, "PRAGMA journal_mode"))
                db.execSQL("INSERT INTO items VALUES('item','Before',NULL)")
                group(db, "edit")
                db.execSQL("UPDATE items SET label='After' WHERE id='item'")
                val result = LocalHistoryInverse.execute(db, "edit")
                assertTrue(result.toString(), result is LocalInverseResult.Verified && result.applied)
            }
            withDatabase(name) { db ->
                assertEquals("wal", text(db, "PRAGMA journal_mode"))
                assertEquals("Before", text(db, "SELECT label FROM items"))
                val original = LocalHistoryStore.byTransaction(db, "edit").single()
                val compensation = requireNotNull(original.revertedBy)
                assertEquals("hub_undo", LocalHistoryStore.byTransaction(db, compensation).single().source)
            }
        } finally { context.deleteDatabase(name) }
    }
}
