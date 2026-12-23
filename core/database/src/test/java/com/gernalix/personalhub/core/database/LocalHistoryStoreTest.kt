package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalHistoryStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: (SupportSQLiteDatabase) -> Unit) {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE items(id TEXT PRIMARY KEY NOT NULL,value TEXT COLLATE NOCASE,photo BLOB,number REAL,amount INTEGER)")
                        HubActivityCapture.createInternalTables(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade expected")
                }).build(),
        )
        try {
            val db = helper.writableDatabase
            LocalHistoryStore.install(db)
            context(db, "test-action")
            block(db)
        } finally { helper.close() }
    }

    private fun context(db: SupportSQLiteDatabase, transaction: String) {
        GitDataTracking.setEditContext(db, "user", "editor", "Synthetic history test", transaction)
    }

    private fun insert(db: SupportSQLiteDatabase, id: String = "item", value: String = "Before", photo: ByteArray? = null,
                       number: Double = 1.2345678901234567, amount: Long = Long.MAX_VALUE) {
        db.execSQL("INSERT INTO items(id,value,photo,number,amount) VALUES(?,?,?,?,?)",
            arrayOf<Any?>(id, value, photo, number, amount))
    }

    @Test fun completeTypedPayloadPreservesNulUnicodeBlobAndNumericBitsWithoutGit() = withDatabase { db ->
        val id = "id\u0000with:separator"
        val text = "before\u0000after:’é雪"
        val photo = ByteArray(2 * 1024 * 1024 + 3) { (it * 31).toByte() }
        val number = 1.2345678901234567
        insert(db, id, text, photo, number)
        val change = LocalHistoryStore.byTransaction(db, "test-action").single()
        val row = requireNotNull(LocalHistoryStore.payload(db, change, before = false))
        assertNull(LocalHistoryStore.payload(db, change, before = true))
        assertEquals(id, row["id"])
        assertEquals(text, row["value"])
        assertArrayEquals(photo, row["photo"] as ByteArray)
        assertEquals(number.toBits(), (row["number"] as Double).toBits())
        assertEquals(Long.MAX_VALUE, row["amount"])
        assertEquals(listOf(id), LocalHistoryStore.decodeValues(requireNotNull(change.afterKey)))
        db.query("SELECT name FROM sqlite_master WHERE name IN ('hub_git_events','hub_git_pending')").use {
            assertFalse("Local capture must not install Git transport tables", it.moveToFirst())
        }
    }

    @Test fun updateCapturesOnlyChangedFieldsWithoutDuplicatingAnUnchangedOriginalPhoto() = withDatabase { db ->
        insert(db, photo = ByteArray(3 * 1024 * 1024) { 7 })
        context(db, "rename")
        db.execSQL("UPDATE items SET value='After' WHERE id='item'")
        db.execSQL("UPDATE items SET value='After' WHERE id='item'")
        val change = LocalHistoryStore.byTransaction(db, "rename").single()
        assertEquals(listOf("value"), change.columns)
        assertEquals(mapOf("value" to "Before"), LocalHistoryStore.payload(db, change, before = true))
        assertEquals(mapOf("value" to "After"), LocalHistoryStore.payload(db, change, before = false))
        db.query("SELECT length(before_payload)+length(after_payload) FROM ${LocalHistoryStore.TABLE} WHERE event_id=?",
            arrayOf(change.id)).use { assertTrue(it.moveToFirst()); assertTrue(it.getLong(0) < 100L) }
    }

    @Test fun replaceMustRetainTheDeletedRowAsWellAsTheInsertedRow() = withDatabase { db ->
        insert(db)
        context(db, "replace")
        db.execSQL("INSERT OR REPLACE INTO items(id,value) VALUES('item','Replaced')")
        val changes = LocalHistoryStore.byTransaction(db, "replace")
        assertEquals(listOf("DELETE", "INSERT"), changes.map { it.operation })
        assertEquals("Before", LocalHistoryStore.payload(db, changes.first(), before = true)?.get("value"))
    }

    @Test fun replaceThroughAnotherUniqueKeyRetainsTheEvictedPrimaryKey() = withDatabase { db ->
        db.execSQL("CREATE UNIQUE INDEX unique_item_value ON items(value)")
        insert(db)
        context(db, "unique-replace")
        db.execSQL("INSERT OR REPLACE INTO items(id,value) VALUES('replacement-id','Before')")
        val changes = LocalHistoryStore.byTransaction(db, "unique-replace")
        assertEquals(listOf("DELETE", "INSERT"), changes.map { it.operation })
        assertEquals("item", LocalHistoryStore.payload(db, changes.first(), before = true)?.get("id"))
        assertEquals("replacement-id", LocalHistoryStore.payload(db, changes.last(), before = false)?.get("id"))
    }

    @Test fun transactionRollbackLeavesNoHistoryAndCommittedRowsKeepActualOrderAndProvenance() = withDatabase { db ->
        db.beginTransaction()
        try { insert(db) } finally { db.endTransaction() }
        assertTrue(LocalHistoryStore.byTransaction(db, "test-action").isEmpty())
        db.beginTransaction()
        try {
            insert(db)
            db.execSQL("UPDATE items SET value='Changed' WHERE id='item'")
            db.execSQL("DELETE FROM items WHERE id='item'")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val changes = LocalHistoryStore.byTransaction(db, "test-action")
        assertEquals(listOf("INSERT", "UPDATE", "DELETE"), changes.map { it.operation })
        assertTrue(changes.zipWithNext().all { (a, b) -> a.sequence < b.sequence })
        assertTrue(changes.all { it.actor == "user" && it.source == "editor" && it.reason == "Synthetic history test" })
        assertEquals("Changed", LocalHistoryStore.payload(db, changes.last(), before = true)?.get("value"))
        assertNull(LocalHistoryStore.payload(db, changes.last(), before = false))
    }

    @Test fun primaryKeyChangesRetainBothIdentitiesAndInstallationIsIdempotent() = withDatabase { db ->
        insert(db)
        context(db, "new-identity")
        db.execSQL("UPDATE items SET id='new-key' WHERE id='item'")
        val change = LocalHistoryStore.byTransaction(db, "new-identity").single()
        assertEquals(listOf("item"), LocalHistoryStore.decodeValues(requireNotNull(change.beforeKey)))
        assertEquals(listOf("new-key"), LocalHistoryStore.decodeValues(requireNotNull(change.afterKey)))
        fun schemaVersion(): Long = db.query("PRAGMA schema_version").use { check(it.moveToFirst()); it.getLong(0) }
        val version = schemaVersion()
        LocalHistoryStore.install(db)
        assertEquals(version, schemaVersion())
        assertEquals(listOf(change), LocalHistoryStore.byTransaction(db, "new-identity"))
    }

    @Test fun floatingPointBoundaryValuesAndNullRoundTripExactly() = withDatabase { db ->
        val values = listOf(Double.MIN_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, Math.PI, Math.nextUp(1.0))
        values.forEachIndexed { index, value -> insert(db, id = "value-$index", number = value, amount = Long.MIN_VALUE) }
        LocalHistoryStore.byTransaction(db, "test-action").forEachIndexed { index, change ->
            val payload = requireNotNull(LocalHistoryStore.payload(db, change, before = false))
            assertEquals(values[index].toBits(), (payload["number"] as Double).toBits())
            assertEquals(Long.MIN_VALUE, payload["amount"])
            assertNull(payload["photo"])
        }
    }

    @Test fun nocaseCollationAndEqualNumericValuesCannotHideStorageChanges() = withDatabase { db ->
        db.execSQL("INSERT INTO items(id,value,photo,number,amount) VALUES('item','Before',1,1.0,1)")
        context(db, "case-and-type")
        db.execSQL("UPDATE items SET value='before',photo=CAST(1 AS REAL) WHERE id='item'")
        val change = LocalHistoryStore.byTransaction(db, "case-and-type").single()
        assertEquals(listOf("value", "photo"), change.columns)
        assertEquals(mapOf("value" to "Before", "photo" to 1L), LocalHistoryStore.payload(db, change, before = true))
        assertEquals(mapOf("value" to "before", "photo" to 1.0), LocalHistoryStore.payload(db, change, before = false))
    }

    @Test fun malformedTypedPayloadsAreRejectedRatherThanReinterpreted() {
        for (encoded in listOf("nextra", "qvalue", "t0", "tFF", "bXZ", "i9223372036854775808", "rNaN")) {
            assertThrows("Malformed local history value", Exception::class.java) {
                LocalHistoryStore.decodeValues(encoded)
            }
        }
    }

    @Test fun gitAcknowledgementAndDisablingTrackingCannotDeleteLocalHistory() {
        val name = "local-history-${UUID.randomUUID()}.db"
        var owner = PersonalHubDatabase.openTemporary(context, name)
        try {
            val db = owner.openHelper.writableDatabase
            db.beginTransaction()
            try {
                GitDataTracking.install(db, enqueueAll = false)
                context(db, "preserved")
                db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('history-account','Before','DKK','0',1,1)")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val saved = LocalHistoryStore.byTransaction(db, "preserved").single { it.table == "finance_accounts" }
            val pending = GitDataTracking.pending(db)
            val ids = GitDataTracking.events(db).map { it.id }
            assertTrue(ids.isNotEmpty())
            GitDataTracking.acknowledge(db, pending, ids)
            assertTrue(GitDataTracking.events(db).isEmpty())
            assertEquals("Before", LocalHistoryStore.payload(db, saved, before = false)?.get("name"))
            assertFalse(LocalHistoryStore.TABLE in GitDataTracking.tables(db))
            db.beginTransaction()
            try {
                GitDataTracking.uninstall(db)
                context(db, "offline-rename")
                db.execSQL("UPDATE finance_accounts SET name='Offline' WHERE id='history-account'")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val renamed = LocalHistoryStore.byTransaction(db, "offline-rename").single()
            assertEquals(mapOf("name" to "Before"), LocalHistoryStore.payload(db, renamed, before = true))
            assertEquals(mapOf("name" to "Offline"), LocalHistoryStore.payload(db, renamed, before = false))
            owner.close()
            owner = PersonalHubDatabase.openTemporary(context, name)
            val reopened = owner.openHelper.writableDatabase
            assertEquals("Before", LocalHistoryStore.payload(reopened, saved, before = false)?.get("name"))
            assertEquals(listOf(renamed), LocalHistoryStore.byTransaction(reopened, "offline-rename"))
        } finally {
            owner.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun reopeningCachedDatabaseCannotReuseAContextLeftByAnInterruptedWriter() {
        val name = "local-history-stale-${UUID.randomUUID()}.db"
        var owner = PersonalHubDatabase.openTemporary(context, name)
        try {
            var db = owner.openHelper.writableDatabase
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('stale-context','Before','DKK','0',1,1)")
            // A process may terminate after persisting context, before its writer's finally block.
            GitDataTracking.setEditContext(db, "user", "editor", "Interrupted action", "stale-action")
            owner.close()
            owner = PersonalHubDatabase.openTemporary(context, name)
            db = owner.openHelper.writableDatabase
            db.query("SELECT count(*) FROM hub_git_edit_context").use { assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)) }
            db.execSQL("UPDATE finance_accounts SET name='Next action' WHERE id='stale-context'")
            assertTrue(LocalHistoryStore.byTransaction(db, "stale-action").isEmpty())
            db.query("SELECT transaction_id,actor,source FROM hub_local_changes WHERE operation='UPDATE' ORDER BY sequence DESC LIMIT 1").use {
                assertTrue(it.moveToFirst()); assertTrue(it.getString(0).startsWith("txn:"))
                assertEquals("user", it.getString(1)); assertEquals("ui", it.getString(2))
            }
        } finally {
            owner.close()
            context.deleteDatabase(name)
        }
    }
}
