package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryInverse
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalInverseConflict
import com.gernalix.personalhub.core.database.capsules.history.LocalInverseResult
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalHistoryInverseTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: (SupportSQLiteDatabase) -> Unit) {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onConfigure(db: SupportSQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE items(id TEXT PRIMARY KEY NOT NULL,value TEXT,other TEXT,photo BLOB)")
                        db.execSQL("CREATE TABLE children(id TEXT PRIMARY KEY NOT NULL,parent TEXT NOT NULL REFERENCES items(id) ON DELETE CASCADE ON UPDATE CASCADE,value TEXT)")
                        db.execSQL("CREATE TABLE edges(parent TEXT NOT NULL REFERENCES items(id) ON DELETE CASCADE,slot INTEGER NOT NULL,value TEXT,PRIMARY KEY(parent,slot))")
                        db.execSQL("CREATE TABLE audit_events(id INTEGER PRIMARY KEY,item TEXT REFERENCES items(id) ON DELETE CASCADE)")
                        HubActivityCapture.createInternalTables(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade")
                }).build(),
        )
        try {
            val db = helper.writableDatabase
            LocalHistoryStore.install(db)
            group(db, "seed")
            block(db)
        } finally { helper.close() }
    }

    private fun group(db: SupportSQLiteDatabase, name: String) = GitDataTracking.setEditContext(db, "user", "editor", null, name)
    private fun row(db: SupportSQLiteDatabase, id: String, value: String = "Before") =
        db.execSQL("INSERT INTO items(id,value) VALUES(?,?)", arrayOf(id, value))
    private fun text(db: SupportSQLiteDatabase, sql: String): String? = db.query(sql).use {
        if (!it.moveToFirst() || it.isNull(0)) null else it.getString(0)
    }
    private fun count(db: SupportSQLiteDatabase, table: String): Long = db.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); it.getLong(0) }
    private fun success(result: LocalInverseResult): LocalInverseResult.Verified {
        assertTrue(result.toString(), result is LocalInverseResult.Verified)
        return result as LocalInverseResult.Verified
    }

    @Test fun sparseUpdatePreservesLaterUnrelatedFieldsAndRecordsOneCompensation() = withDatabase { db ->
        row(db, "a")
        group(db, "rename")
        db.execSQL("UPDATE items SET value='After' WHERE id='a'")
        group(db, "later")
        db.execSQL("UPDATE items SET other='Keep this' WHERE id='a'")
        val result = success(LocalHistoryInverse.execute(db, "rename"))
        assertTrue(result.applied)
        assertEquals("Before", text(db, "SELECT value FROM items WHERE id='a'"))
        assertEquals("Keep this", text(db, "SELECT other FROM items WHERE id='a'"))
        assertTrue(LocalHistoryStore.byTransaction(db, "rename").all { it.revertedBy == result.compensationTransaction })
        val compensation = LocalHistoryStore.byTransaction(db, requireNotNull(result.compensationTransaction)).single()
        assertEquals("hub_undo", compensation.source)
        assertEquals(mapOf("value" to "After"), LocalHistoryStore.payload(db, compensation, before = true))
        assertEquals(mapOf("value" to "Before"), LocalHistoryStore.payload(db, compensation, before = false))
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.ALREADY_REVERTED), LocalHistoryInverse.execute(db, "rename"))
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.NOT_REVERSIBLE), LocalHistoryInverse.execute(db, result.compensationTransaction))
    }

    @Test fun seededEditsPreviewAndUndoMatchAnIndependentRowModel() {
        for (seed in listOf(29, 112, 20261210)) {
            withDatabase { db ->
                val random = Random(seed)
                val expected = mutableMapOf<String, String>()
                fun rows() = db.query("SELECT id,value FROM items").use { cursor ->
                    buildMap {
                        while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
                    }
                }

                repeat(36) { step ->
                    val id = "item-${random.nextInt(5)}"
                    val value = "seed-$seed-step-$step"
                    val label = "seed=$seed step=$step"
                    val transaction = "edit-$step"
                    val before = expected.toMap()
                    group(db, transaction)
                    if (id !in expected) {
                        row(db, id, value)
                        expected[id] = value
                    } else if (random.nextBoolean()) {
                        db.execSQL("UPDATE items SET value=? WHERE id=?", arrayOf(value, id))
                        expected[id] = value
                    } else {
                        db.execSQL("DELETE FROM items WHERE id=?", arrayOf(id))
                        expected.remove(id)
                    }
                    assertEquals(label, expected, rows())

                    val history = count(db, LocalHistoryStore.TABLE)
                    assertFalse(label, success(LocalHistoryInverse.execute(db, transaction, previewOnly = true)).applied)
                    assertEquals(label, expected, rows())
                    assertEquals(label, history, count(db, LocalHistoryStore.TABLE))

                    if (random.nextBoolean()) {
                        assertTrue(label, success(LocalHistoryInverse.execute(db, transaction)).applied)
                        expected.clear()
                        expected.putAll(before)
                        assertEquals(
                            label,
                            LocalInverseResult.Conflict(LocalInverseConflict.ALREADY_REVERTED),
                            LocalHistoryInverse.execute(db, transaction),
                        )
                    }
                    assertEquals(label, expected, rows())
                    db.query("PRAGMA integrity_check").use {
                        assertTrue(label, it.moveToFirst())
                        assertEquals(label, "ok", it.getString(0))
                        assertFalse(label, it.moveToNext())
                    }
                    db.query("PRAGMA foreign_key_check").use { assertFalse(label, it.moveToFirst()) }
                }
            }
        }
    }

    @Test fun staleMemberPreventsEveryPartOfAGroupedUndo() = withDatabase { db ->
        row(db, "a"); row(db, "b")
        group(db, "batch")
        db.execSQL("UPDATE items SET value='Batch'")
        group(db, "later")
        db.execSQL("UPDATE items SET value='Later' WHERE id='b'")
        val history = count(db, LocalHistoryStore.TABLE)
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.STALE), LocalHistoryInverse.execute(db, "batch"))
        assertEquals("Batch", text(db, "SELECT value FROM items WHERE id='a'"))
        assertEquals("Later", text(db, "SELECT value FROM items WHERE id='b'"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
    }

    @Test fun lateUniqueConstraintRollsBackEarlierDeletesAndTheirHistory() = withDatabase { db ->
        db.execSQL("CREATE UNIQUE INDEX item_value ON items(value)")
        row(db, "old", "Unique")
        group(db, "batch")
        db.execSQL("DELETE FROM items WHERE id='old'")
        row(db, "new", "New")
        group(db, "later")
        row(db, "blocker", "Unique")
        val history = count(db, LocalHistoryStore.TABLE)
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.CONSTRAINT), LocalHistoryInverse.execute(db, "batch"))
        assertEquals("New", text(db, "SELECT value FROM items WHERE id='new'"))
        assertEquals("Unique", text(db, "SELECT value FROM items WHERE id='blocker'"))
        assertNull(text(db, "SELECT value FROM items WHERE id='old'"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
        assertTrue(LocalHistoryStore.byTransaction(db, "batch").all { it.revertedBy == null })
    }

    @Test fun cascadeCannotDeleteAChildAddedByALaterAction() = withDatabase { db ->
        group(db, "create"); row(db, "parent")
        group(db, "later")
        db.execSQL("INSERT INTO children VALUES('child','parent','Keep')")
        val history = count(db, LocalHistoryStore.TABLE)
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.UNEXPECTED_EFFECT), LocalHistoryInverse.execute(db, "create"))
        assertEquals(1L, count(db, "items")); assertEquals(1L, count(db, "children"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
    }

    @Test fun appendOnlyAuditReferencesArePreserved() = withDatabase { db ->
        group(db, "create"); row(db, "parent")
        db.execSQL("INSERT INTO audit_events VALUES(1,'parent')")
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.CONSTRAINT), LocalHistoryInverse.execute(db, "create"))
        assertEquals(1L, count(db, "items")); assertEquals(1L, count(db, "audit_events"))
    }

    @Test fun groupCanRemoveItsOwnParentChildrenAndCompositeKeys() = withDatabase { db ->
        group(db, "create"); row(db, "parent")
        db.execSQL("INSERT INTO children VALUES('child','parent','Child')")
        db.execSQL("INSERT INTO edges VALUES('parent',1,'Edge')")
        assertEquals(3, success(LocalHistoryInverse.execute(db, "create")).rows)
        assertEquals(0L, count(db, "items")); assertEquals(0L, count(db, "children")); assertEquals(0L, count(db, "edges"))
    }

    @Test fun deletedParentIsRestoredBeforeItsCascadedChildren() = withDatabase { db ->
        row(db, "parent")
        db.execSQL("INSERT INTO children VALUES('child','parent','Child')")
        group(db, "delete")
        db.execSQL("DELETE FROM items WHERE id='parent'")
        success(LocalHistoryInverse.execute(db, "delete"))
        assertEquals(1L, count(db, "items")); assertEquals(1L, count(db, "children"))
        assertEquals("parent", text(db, "SELECT parent FROM children"))
    }

    @Test fun primaryKeyCascadeCanRestoreAChildBeforeItsOwnInverseStep() = withDatabase { db ->
        row(db, "old")
        db.execSQL("INSERT INTO children VALUES('child','old','Child')")
        group(db, "move")
        db.execSQL("UPDATE items SET id='moved' WHERE id='old'")
        success(LocalHistoryInverse.execute(db, "move"))
        assertEquals("old", text(db, "SELECT id FROM items"))
        assertEquals("old", text(db, "SELECT parent FROM children"))
    }

    @Test fun replaceAndRepeatedUpdatesCollapseToTheOriginalRow() = withDatabase { db ->
        row(db, "a")
        group(db, "replace")
        db.execSQL("INSERT OR REPLACE INTO items(id,value) VALUES('a','Middle')")
        db.execSQL("UPDATE items SET value='After' WHERE id='a'")
        assertEquals(1, success(LocalHistoryInverse.execute(db, "replace")).rows)
        assertEquals("Before", text(db, "SELECT value FROM items WHERE id='a'"))
    }

    @Test fun previewRollsBackAllDataHistoryAndContextChanges() = withDatabase { db ->
        row(db, "a")
        group(db, "rename"); db.execSQL("UPDATE items SET value='After' WHERE id='a'")
        val history = count(db, LocalHistoryStore.TABLE)
        val preview = success(LocalHistoryInverse.execute(db, "rename", previewOnly = true))
        assertFalse(preview.applied); assertNull(preview.compensationTransaction)
        assertEquals("After", text(db, "SELECT value FROM items WHERE id='a'"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
        assertTrue(LocalHistoryStore.byTransaction(db, "rename").all { it.revertedBy == null })
        assertEquals("rename", text(db, "SELECT group_id FROM hub_git_edit_context"))
        assertEquals(0L, count(db, "hub_activity_undo_context"))
    }

    @Test fun originalPhotoLargerThanACursorWindowIsComparedAndRestoredInChunks() = withDatabase { db ->
        val photo = ByteArray(3 * 1024 * 1024 + 5) { (it * 29).toByte() }
        db.execSQL("INSERT INTO items(id,value,photo) VALUES('a','Original',?)", arrayOf(photo))
        group(db, "replace-photo-row")
        db.execSQL("INSERT OR REPLACE INTO items(id,value,photo) VALUES('a','After',NULL)")
        success(LocalHistoryInverse.execute(db, "replace-photo-row"))
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var offset = 0
        while (offset < photo.size) {
            val chunk = db.query("SELECT substr(photo,?,?) FROM items WHERE id='a'", arrayOf<Any>(offset + 1, 256 * 1024)).use {
                assertTrue(it.moveToFirst()); it.getBlob(0)
            }
            assertTrue(chunk.isNotEmpty()); digest.update(chunk); offset += chunk.size
        }
        assertEquals(photo.size, offset)
        assertArrayEquals(java.security.MessageDigest.getInstance("SHA-256").digest(photo), digest.digest())
    }

    @Test fun netNoopIsNotAdvertisedAsAnAppliedUndo() = withDatabase { db ->
        row(db, "a")
        group(db, "noop")
        db.execSQL("UPDATE items SET value='Intermediate' WHERE id='a'")
        db.execSQL("UPDATE items SET value='Before' WHERE id='a'")
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.NOT_REVERSIBLE), LocalHistoryInverse.execute(db, "noop"))
        assertTrue(LocalHistoryStore.byTransaction(db, "noop").all { it.revertedBy == null })
    }

    @Test fun failedNestedUndoPreservesTheCallersUnrelatedTransaction() = withDatabase { db ->
        row(db, "a")
        group(db, "rename"); db.execSQL("UPDATE items SET value='After' WHERE id='a'")
        group(db, "later"); db.execSQL("UPDATE items SET value='Later' WHERE id='a'")
        db.beginTransaction()
        try {
            row(db, "unrelated", "Keep")
            assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.STALE), LocalHistoryInverse.execute(db, "rename"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        assertEquals("Keep", text(db, "SELECT value FROM items WHERE id='unrelated'"))
        assertEquals("Later", text(db, "SELECT value FROM items WHERE id='a'"))
    }

    @Test fun unexpectedTriggerUpdateToAnUnrelatedColumnIsRolledBack() = withDatabase { db ->
        row(db, "a")
        db.execSQL("CREATE TRIGGER unexpected AFTER UPDATE ON items WHEN NEW.value='Before' AND OLD.value<>NEW.value BEGIN UPDATE items SET other='Unexpected' WHERE id=NEW.id; END")
        group(db, "rename"); db.execSQL("UPDATE items SET value='After' WHERE id='a'")
        val history = count(db, LocalHistoryStore.TABLE)
        assertEquals(LocalInverseResult.Conflict(LocalInverseConflict.UNEXPECTED_EFFECT), LocalHistoryInverse.execute(db, "rename"))
        assertEquals("After", text(db, "SELECT value FROM items WHERE id='a'"))
        assertNull(text(db, "SELECT other FROM items WHERE id='a'"))
        assertEquals(history, count(db, LocalHistoryStore.TABLE))
    }

    @Test fun cancellationAfterOneDeleteRestoresEveryRowAndIsPropagated() = withDatabase { db ->
        group(db, "create"); row(db, "a"); row(db, "b")
        val history = count(db, LocalHistoryStore.TABLE)
        assertThrows(CancellationException::class.java) {
            LocalHistoryInverse.execute(db, "create", checkCancelled = {
                if (text(db, "SELECT id FROM items WHERE id='b'") == null) throw CancellationException("Synthetic cancel")
            })
        }
        assertEquals(2L, count(db, "items")); assertEquals(history, count(db, LocalHistoryStore.TABLE))
        assertTrue(LocalHistoryStore.byTransaction(db, "create").all { it.revertedBy == null })
    }
}
