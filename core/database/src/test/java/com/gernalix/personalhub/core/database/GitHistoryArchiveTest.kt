package com.gernalix.personalhub.core.database

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryArchive
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GitHistoryArchiveTest {
    private fun database(block: (SupportSQLiteDatabase) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE hub_generation(id INTEGER PRIMARY KEY,generation INTEGER NOT NULL)")
                    db.execSQL("INSERT INTO hub_generation VALUES(1,0)")
                    ArchivedHistoryStore.install(db)
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("No upgrade")
            }).build())
        try { block(helper.writableDatabase) } finally { helper.close() }
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun signature(bytes: ByteArray): ByteArray {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val signed = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(bytes); sign() }
        return JSONObject().put("format_version", 1).put("algorithm", "SHA256withECDSA")
            .put("payload_sha256", hash(bytes))
            .put("public_key_spki_base64", Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
            .put("signature_base64", Base64.encodeToString(signed, Base64.NO_WRAP)).toString().toByteArray()
    }

    private fun event(id: String = "old-edit", text: String = "before"): JSONObject = JSONObject()
        .put("format_version", 1).put("event_id", id).put("timestamp_ms", 1234L)
        .put("author", "synthetic").put("source", "editor").put("group_id", "original-group")
        .put("table", "items").put("operation", "update").put("row_key", "273127")
        .put("before", JSONObject().put("title", text)).put("after", JSONObject().put("title", "after"))

    private fun preserve(db: SupportSQLiteDatabase, event: JSONObject, read: (String) -> ByteArray = { error("No remote objects expected") }) {
        val bytes = (event.toString() + "\n").toByteArray()
        GitHistoryArchive.preserve(db, bytes, signature(bytes), read)
    }

    @Test fun signedPayloadRetainsLargeUnicodeAndOriginalIdentityWithoutGeneratingLiveEdits() = database { db ->
        val text = "雪\u0000😀:".repeat(300_000)
        preserve(db, event(text = text))
        val row = requireNotNull(ArchivedHistoryStore.event(db, "old-edit"))
        assertEquals(text, row.getJSONObject("before").getString("title"))
        assertEquals("original-group", row.getString("group_id"))
        assertEquals(1234L, row.getLong("timestamp_ms"))
        assertEquals(emptySet<String>(), LocalHistoryStore.captureTables(ArchivedHistoryStore.tables))
        assertTrue(SyncJournal.excluded.containsAll(ArchivedHistoryStore.tables))
        assertNull(ArchivedHistoryStore.event(db, "missing"))
    }

    @Test fun binaryObjectsSurviveInLocalStorageAndRepeatedBatchNeedsNoObjectTransport() = database { db ->
        val bytes = ByteArray(2 * 1024 * 1024 + 3) { (it * 37).toByte() }
        val hash = hash(bytes)
        val obj = JSONObject().put("\$object", hash).put("path", "objects/sha256/${hash.take(2)}/$hash.bin").put("size", bytes.size)
        val event = event().put("before", JSONObject().put("photo", obj))
        var reads = 0
        preserve(db, event) { reads++; bytes }
        preserve(db, event) { error("Local preserved object must be reused") }
        assertEquals(1, reads)
        assertArrayEquals(bytes, ArchivedHistoryStore.objectBytes(db, hash))
    }

    @Test fun alteredSignatureCannotInsertAnyHistory() = database { db ->
        val bytes = event().toString().toByteArray()
        val signature = signature(bytes)
        assertThrows(Exception::class.java) { GitHistoryArchive.preserve(db, bytes + byteArrayOf(32), signature) { error("No read") } }
        assertNull(ArchivedHistoryStore.event(db, "old-edit"))
    }

    @Test fun badObjectRollsBackEarlierEventsAndObjectsFromWholeBatch() = database { db ->
        val value = byteArrayOf(1, 2, 3)
        val hash = hash(value)
        val bad = event("bad").put("after", JSONObject().put("photo", JSONObject().put("\$object", hash)
            .put("path", "objects/sha256/${hash.take(2)}/$hash.bin").put("size", 3)))
        val bytes = (event().toString() + "\n" + bad.toString()).toByteArray()
        assertThrows(Exception::class.java) { GitHistoryArchive.preserve(db, bytes, signature(bytes)) { byteArrayOf(4, 5, 6) } }
        assertNull(ArchivedHistoryStore.event(db, "old-edit"))
        assertNull(ArchivedHistoryStore.event(db, "bad"))
        assertNull(ArchivedHistoryStore.objectBytes(db, hash))
        assertEquals(0L, db.query("SELECT generation FROM hub_generation WHERE id=1").use { it.moveToFirst(); it.getLong(0) })
    }

    @Test fun identicalReorderedJsonIsIdempotentButConflictingIdentityNeverOverwrites() = database { db ->
        val first = event()
        preserve(db, first)
        val reordered = JSONObject()
        first.keys().asSequence().toList().reversed().forEach { reordered.put(it, first.get(it)) }
        preserve(db, reordered)
        assertThrows(Exception::class.java) { preserve(db, event(text = "different")) }
        assertEquals("before", ArchivedHistoryStore.event(db, "old-edit")!!.getJSONObject("before").getString("title"))
        assertEquals(1L, db.query("SELECT count(*) FROM ${ArchivedHistoryStore.EVENTS}").use { it.moveToFirst(); it.getLong(0) })
        assertEquals(1L, db.query("SELECT generation FROM hub_generation WHERE id=1").use { it.moveToFirst(); it.getLong(0) })
    }

    @Test fun corruptedLocalBytesFailClosedAndInstallationKeepsExistingHistory() = database { db ->
        preserve(db, event())
        ArchivedHistoryStore.install(db)
        assertNotNull(ArchivedHistoryStore.event(db, "old-edit"))
        db.execSQL("UPDATE ${ArchivedHistoryStore.EVENTS} SET payload=?", arrayOf(byteArrayOf(1)))
        assertThrows(Exception::class.java) { ArchivedHistoryStore.event(db, "old-edit") }
        val value = byteArrayOf(1, 2)
        val hash = hash(value)
        ArchivedHistoryStore.preserveObject(db, hash, value)
        db.execSQL("UPDATE ${ArchivedHistoryStore.OBJECTS} SET payload=?", arrayOf(byteArrayOf(2, 1)))
        assertThrows(Exception::class.java) { ArchivedHistoryStore.objectBytes(db, hash) }
    }

    @Test fun actualHistoryDetailAndProjectionWorkAfterReopenWithoutRemoteConfiguration() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            preserve(db, event())
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group','items','UPDATE','273127','title','unavailable.jsonl','offline')""")
            PersonalHubDatabase.closeInstance()
            val snapshot = java.io.File(context.cacheDir, "synthetic-history-snapshot.db")
            try {
                DatabaseVault.snapshot(context, snapshot)
                assertTrue(DatabaseVault.validate(context, snapshot) >= 0)
                SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
                    copy.rawQuery("SELECT payload FROM hub_history_archived_events WHERE event_id='old-edit'", null).use {
                        assertTrue(it.moveToFirst())
                        assertEquals("original-group", JSONObject(it.getBlob(0).decodeToString()).getString("group_id"))
                    }
                }
            } finally { snapshot.delete() }
            PersonalHubDatabase.get(context).openHelper.writableDatabase
            GitHistory.stats(context) // Initial legacy statistics repair is a separate, real cache write.
            var mutationNotifications = 0
            val observer: () -> Unit = { mutationNotifications++ }
            DatabaseGate.addMutationObserver(observer)
            val detail = try {
                GitHistory.recent(context, 50)
                GitHistory.stats(context)
                GitHistory.detail(context, "old-edit")
            } finally { DatabaseGate.removeMutationObserver(observer) }
            assertEquals("Cached history read APIs must not emit mutation notifications", 0, mutationNotifications)
            assertEquals("before", JSONObject(requireNotNull(detail.before)).getString("title"))
            assertEquals("after", JSONObject(requireNotNull(detail.after)).getString("title"))
            val display = GitHistory.recentForDisplay(context, 50).single()
            assertEquals("before", JSONObject(requireNotNull(display.displayBefore)).getString("title"))
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL(
                "UPDATE hub_git_history_index SET table_name='different_table' WHERE id='old-edit'")
            assertThrows(Exception::class.java) { GitHistory.detail(context, "old-edit") }
            PersonalHubDatabase.get(context).openHelper.writableDatabase.execSQL("""INSERT INTO hub_git_history_index(
                id,occurred_at,author,source,table_name,operation,row_key,changed_columns,history_path,commit_sha)
                VALUES('not-preserved',1234,'synthetic','editor','items','UPDATE','273127','title','offline','offline')""")
            val missing = assertThrows(IllegalStateException::class.java) { GitHistory.detail(context, "not-preserved") }
            assertEquals("Historical details have not been preserved locally", missing.message)
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun preservedCompensationsCannotBeUndoneFromTheRawHistoryRoute() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('archived-account','after','DKK','0',1,1)")
            val key = db.query("SELECT hex(quote('archived-account'))").use { it.moveToFirst(); it.getString(0) }
            for (source in listOf("hub_undo", "history_revert", "history_bulk_revert")) {
                val id = "synthetic-$source"
                val payload = event().put("event_id", id).put("group_id", id)
                    .put("source", source).put("table", "finance_accounts").put("row_key", key)
                    .put("changed_columns", JSONArray().put("name"))
                    .put("before", JSONObject().put("name", "before"))
                    .put("after", JSONObject().put("name", "after"))
                preserve(db, payload)
                db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                    operation,row_key,changed_columns,history_path,commit_sha) VALUES
                    (?,1234,'synthetic',?,?,'finance_accounts','UPDATE',?,'name','unavailable.jsonl','offline')""",
                    arrayOf(id, source, id, key))
                assertFalse(source, GitHistory.previewRevert(context, id).safe)
                assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, id) }
            }
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "synthetic", 0, 2000) }
            db.query("SELECT name FROM finance_accounts WHERE id='archived-account'").use {
                assertTrue(it.moveToFirst()); assertEquals("after", it.getString(0))
            }
            db.query("SELECT count(*) FROM hub_git_history_index WHERE reverted_by IS NOT NULL").use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun archivedWordPulseTimingCannotExcludeLaterSamples() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO wordpulse_sessions(id,started_at_utc_ms,ended_at_utc_ms) VALUES('synthetic-words',1000,11000)")
            db.execSQL("INSERT INTO word_entries(original_word,normalized_word,created_at_utc_ms,session_id) VALUES('Example','example',10500,'synthetic-words')")
            val key = db.query("SELECT hex(quote('synthetic-words'))").use { it.moveToFirst(); it.getString(0) }
            val payload = event().put("table", "wordpulse_sessions").put("row_key", key)
                .put("changed_columns", JSONArray().put("ended_at_utc_ms"))
                .put("before", JSONObject().put("ended_at_utc_ms", 10000))
                .put("after", JSONObject().put("ended_at_utc_ms", 11000))
            preserve(db, payload)
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group','wordpulse_sessions','UPDATE',?,'ended_at_utc_ms','unavailable.jsonl','offline')""", arrayOf(key))
            assertFalse(GitHistory.previewRevert(context, "old-edit").safe)
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "old-edit") }
            db.query("SELECT ended_at_utc_ms FROM wordpulse_sessions WHERE id='synthetic-words'").use {
                assertTrue(it.moveToFirst()); assertEquals(11000L, it.getLong(0))
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun archivedWordPulseCreateCannotCascadeLaterSamples() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO wordpulse_sessions(id,started_at_utc_ms,ended_at_utc_ms) VALUES('synthetic-words',1000,11000)")
            db.execSQL("INSERT INTO word_entries(original_word,normalized_word,created_at_utc_ms,session_id) VALUES('Example','example',10500,'synthetic-words')")
            val key = db.query("SELECT hex(quote('synthetic-words'))").use { it.moveToFirst(); it.getString(0) }
            val payload = event().put("table", "wordpulse_sessions").put("row_key", key)
                .put("operation", "INSERT").apply { remove("before") }
                .put("changed_columns", JSONArray().put("id").put("started_at_utc_ms").put("ended_at_utc_ms"))
                .put("after", JSONObject().put("id", "synthetic-words")
                    .put("started_at_utc_ms", 1000).put("ended_at_utc_ms", 11000))
            preserve(db, payload)
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group','wordpulse_sessions','INSERT',?,'id,started_at_utc_ms,ended_at_utc_ms','unavailable.jsonl','offline')""", arrayOf(key))
            assertFalse(GitHistory.previewRevert(context, "old-edit").safe)
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "old-edit") }
            db.query("SELECT count(*) FROM word_entries WHERE session_id='synthetic-words'").use {
                assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0))
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    private fun rejectsArchivedRowInverse(
        table: String, keySql: String, operation: String, row: JSONObject,
        setup: (SupportSQLiteDatabase) -> Unit, verify: (SupportSQLiteDatabase) -> Unit,
        after: JSONObject? = null,
        expectedFailure: Class<out RuntimeException> = IllegalArgumentException::class.java,
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            setup(db)
            val key = db.query("SELECT hex(quote($keySql))").use { it.moveToFirst(); it.getString(0) }
            val columns = row.keys().asSequence().toList()
            val payload = event().put("table", table).put("row_key", key)
                .put("operation", operation).put("changed_columns", JSONArray(columns))
            payload.remove(if (operation == "INSERT") "before" else "after")
            payload.put(if (operation == "INSERT") "after" else "before", row)
            if (after != null) payload.put("after", after)
            preserve(db, payload)
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group',?,?,?,?,'unavailable.jsonl','offline')""",
                arrayOf(table, operation, key, columns.joinToString(",")))
            assertFalse(GitHistory.previewRevert(context, "old-edit").safe)
            assertThrows(expectedFailure) { GitHistory.revertEvent(context, "old-edit") }
            verify(db)
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun archivedWordPulseDeleteCannotRestoreOnlyTheSessionHeader() = rejectsArchivedRowInverse(
        "wordpulse_sessions", "'synthetic-words'", "DELETE",
        JSONObject().put("id", "synthetic-words").put("started_at_utc_ms", 1000).put("ended_at_utc_ms", 11000),
        setup = {},
        verify = { db -> db.query("SELECT id FROM wordpulse_sessions WHERE id='synthetic-words'").use { assertFalse(it.moveToFirst()) } },
    )

    @Test fun archivedFinanceLegCreateCannotDetachLaterTransferAndAttachment() = rejectsArchivedRowInverse(
        "finance_transactions", "1", "INSERT", JSONObject().put("id", 1).put("uuid", "first"),
        setup = { db ->
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('fixture','Fixture','DKK','0',1,1)")
            db.execSQL("INSERT INTO finance_titles(id,name) VALUES(1,'Fixture')")
            db.execSQL("""INSERT INTO finance_transactions(id,accountId,uuid,titleId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt)
                VALUES(1,'fixture','first',1,'-12','DKK',0,'',1,1,1),(2,'fixture','second',1,'12','DKK',0,'',1,1,1)""")
            db.execSQL("INSERT INTO finance_transfers(id,sourceTransactionId,targetTransactionId,createdAt) VALUES('fixture-transfer',1,2,1)")
            db.execSQL("INSERT INTO finance_attachments(id,transactionId,kind,uri,title,createdAt) VALUES('fixture-attachment',1,'URI','content://fixture','',1)")
        },
        verify = { db ->
            for ((table, id) in mapOf("finance_transfers" to "fixture-transfer", "finance_attachments" to "fixture-attachment")) {
                db.query("SELECT id FROM $table").use { assertTrue(it.moveToFirst()); assertEquals(id, it.getString(0)) }
            }
        },
    )

    @Test fun archivedPlaceCreateCannotCascadeLaterAlias() = rejectsArchivedRowInverse(
        "places", "'fixture'", "INSERT", JSONObject().put("uuid", "fixture").put("nickname", "Fixture"),
        setup = { db ->
            db.execSQL("INSERT INTO places(uuid,nickname,lat,lon,created_at,updated_at,archived) VALUES('fixture','Fixture',1,2,1,1,0)")
            db.execSQL("INSERT INTO place_aliases(place_uuid,alias,created_at,updated_at) VALUES('fixture','Late alias',1,1)")
        },
        verify = { db -> db.query("SELECT alias FROM place_aliases WHERE place_uuid='fixture'").use {
            assertTrue(it.moveToFirst()); assertEquals("Late alias", it.getString(0))
        } },
    )

    @Test fun archivedPlaceDeleteCannotReviveOneSideOfAnExistingMerge() = rejectsArchivedRowInverse(
        "places", "'merged-source'", "DELETE",
        JSONObject().put("uuid", "merged-source").put("nickname", "Source")
            .put("archived", 0).put("created_at", 1).put("updated_at", 1),
        expectedFailure = SQLiteConstraintException::class.java,
        setup = { db ->
            db.execSQL("""INSERT INTO places(uuid,nickname,archived,created_at,updated_at)
                VALUES('target','Target',0,1,1),('merged-source','Source',0,1,1)""")
            db.execSQL("INSERT INTO hub_entity_aliases(alias_canonical_id,canonical_id,reason,created_at) VALUES('merged-source','target','place_merge',1)")
            db.execSQL("UPDATE hub_entities SET lifecycle='MERGED' WHERE canonical_id='merged-source'")
            db.execSQL("DELETE FROM places WHERE uuid='merged-source'")
        },
        verify = { db ->
            db.query("SELECT uuid FROM places WHERE uuid='merged-source'").use { assertFalse(it.moveToFirst()) }
            db.query("SELECT canonical_id FROM hub_entity_aliases WHERE alias_canonical_id='merged-source'").use {
                assertTrue(it.moveToFirst())
                assertEquals("target", it.getString(0))
            }
        },
    )

    @Test fun archivedCounterStartCannotCrossAChangedEnd() = rejectsArchivedRowInverse(
        "since_when_counters", "1", "UPDATE", JSONObject().put("initial_timestamp", 20_000),
        setup = { db ->
            db.execSQL("""INSERT INTO since_when_counters(id,title,description,initial_timestamp,end_timestamp,
                color_argb,display_units_json,legacy_tag_ids_json,created_at,mode)
                VALUES(1,'Fixture','',10000,15000,1,'["DAYS"]','[]',1000,'COUNTDOWN')""")
        },
        verify = { db -> db.query("SELECT initial_timestamp,end_timestamp FROM since_when_counters WHERE id=1").use {
            assertTrue(it.moveToFirst())
            assertEquals(10_000L, it.getLong(0))
            assertEquals(15_000L, it.getLong(1))
        } },
        after = JSONObject().put("initial_timestamp", 10_000),
    )

    @Test fun archivedShipmentsAggregateCannotRollBackReminderReceipt() {
        val delivered = JSONObject().put("notified", JSONArray().put("shipment/pickup/version")).toString()
        rejectsArchivedRowInverse(
            "hub_preferences", "'shipments.v1'", "UPDATE", JSONObject().put("json", "{}"),
            setup = { db ->
                db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES('shipments.v1',?)", arrayOf(delivered))
            },
            verify = { db -> db.query("SELECT json FROM hub_preferences WHERE namespace='shipments.v1'").use {
                assertTrue(it.moveToFirst())
                assertEquals(delivered, it.getString(0))
            } },
            after = JSONObject().put("json", delivered),
        )
    }

    @Test fun fullyArchivedPlaceAndFinanceGroupsUndoInReverseDependencyOrder() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO places(uuid,nickname,archived,created_at,updated_at) VALUES('fixture-place','Fixture',0,1,1)")
            db.execSQL("INSERT INTO place_aliases(id,place_uuid,alias,created_at,updated_at) VALUES(1,'fixture-place','Fixture alias',1,1)")
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('fixture-account','Fixture','DKK','0',1,1)")
            db.execSQL("INSERT INTO finance_titles(id,name) VALUES(1,'Fixture')")
            db.execSQL("""INSERT INTO finance_transactions(id,accountId,uuid,titleId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt)
                VALUES(1,'fixture-account','first',1,'-12','DKK',0,'',1,1,1),(2,'fixture-account','second',1,'12','DKK',0,'',1,1,1)""")
            db.execSQL("INSERT INTO finance_transfers(id,sourceTransactionId,targetTransactionId,createdAt) VALUES('fixture-transfer',1,2,1)")

            fun archiveInsert(group: String, table: String, time: Long, key: Any, row: JSONObject): String {
                val id = "$group-$time"
                val rowKey = db.query("SELECT hex(quote(?))", arrayOf(key)).use { it.moveToFirst(); it.getString(0) }
                val columns = row.keys().asSequence().toList()
                val payload = event(id).put("group_id", group).put("timestamp_ms", time)
                    .put("table", table).put("operation", "INSERT").put("row_key", rowKey)
                    .put("changed_columns", JSONArray(columns)).put("after", row)
                payload.remove("before")
                preserve(db, payload)
                db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                    operation,row_key,changed_columns,history_path,commit_sha)
                    VALUES(?,?,'synthetic','editor',?,?,'INSERT',?,?,'unavailable.jsonl','offline')""",
                    arrayOf<Any>(id, time, group, table, rowKey, columns.joinToString(",")))
                return id
            }

            val place = archiveInsert("place-group", "places", 1, "fixture-place", JSONObject().put("uuid", "fixture-place"))
            archiveInsert("place-group", "place_aliases", 2, 1, JSONObject().put("place_uuid", "fixture-place"))
            val transfer = archiveInsert("finance-group", "finance_transactions", 1, 1, JSONObject().put("uuid", "first"))
            archiveInsert("finance-group", "finance_transactions", 2, 2, JSONObject().put("uuid", "second"))
            archiveInsert("finance-group", "finance_transfers", 3, "fixture-transfer",
                JSONObject().put("sourceTransactionId", 1).put("targetTransactionId", 2))
            for (entry in listOf(place, transfer)) {
                assertTrue(GitHistory.previewRevert(context, entry).safe)
                GitHistory.revertEvent(context, entry)
                assertFalse(GitHistory.previewRevert(context, entry).safe)
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            }
            for (table in listOf("places", "place_aliases", "finance_transactions", "finance_transfers")) {
                db.query("SELECT 1 FROM $table").use { assertFalse(it.moveToFirst()) }
            }
            db.query("SELECT id FROM finance_accounts").use {
                assertTrue(it.moveToFirst())
                assertEquals("fixture-account", it.getString(0))
            }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun localSignedEncounterArchiveRejectsUnattributedNotesEvenAfterReturn() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("""INSERT INTO sex_encounters(id,inizio,anale,orale,masturbazione,gruppo,cruising,
                sostanze,eiaculazione,created_at,updated_at,notes) VALUES('encounter',1000,0,0,0,0,0,0,0,1000,1000,'later')""")
            val key = db.query("SELECT hex(quote('encounter'))").use { it.moveToFirst(); it.getString(0) }
            val signed = event().put("table", "sex_encounters").put("row_key", key)
                .put("changed_columns", JSONArray().put("notes"))
                .put("before", JSONObject().put("notes", "original")).put("after", JSONObject().put("notes", "edited"))
            preserve(db, signed)
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group','sex_encounters','UPDATE',?,'notes','unavailable.jsonl','offline')""", arrayOf(key))
            assertFalse(GitHistory.previewRevert(context, "old-edit").safe)
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "old-edit") }
            db.execSQL("UPDATE sex_encounters SET notes='edited' WHERE id='encounter'")
            assertFalse(GitHistory.previewRevert(context, "old-edit").safe)
            assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "old-edit") }
            db.query("SELECT notes FROM sex_encounters WHERE id='encounter'").use {
                assertTrue(it.moveToFirst()); assertEquals("edited", it.getString(0))
            }
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    @Test fun peopleInsertCannotNullAnExternalReferenceToItsPublicId() = mounted { context, db ->
        db.execSQL("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'fixture-person',1,1)")
        val root = indexed(db, peopleInsert())
        db.execSQL("""INSERT INTO sex_encounters(id,inizio,partner_id,anale,orale,masturbazione,gruppo,cruising,
            sostanze,eiaculazione,created_at,updated_at) VALUES('encounter',1,'fixture-person',0,0,0,0,0,0,0,1,1)""")
        assertFalse(GitHistory.previewRevert(context, root).safe)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, root) }
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "synthetic", 0, 10) }
        assertEquals("fixture-person", scalar(db, "SELECT partner_id FROM sex_encounters"))
        assertEquals("fixture-person", scalar(db, "SELECT public_id FROM contacts"))
        assertNull(scalar(db, "SELECT reverted_by FROM hub_git_history_index"))
        assertEquals("fixture-person", ArchivedHistoryStore.event(db, root)!!.getJSONObject("after").getString("public_id"))
        assertIntegrity(db)
    }

    @Test fun peopleGroupUndoesItsCompositeChildButRejectsALaterExternalCascade() = mounted { context, db ->
        db.execSQL("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'fixture-person',1,1)")
        db.execSQL("INSERT INTO tags(id,name,normalized_name,created_at) VALUES(1,'One','one',1),(2,'Two','two',1)")
        db.execSQL("INSERT INTO contact_tags(contact_id,tag_id,added_at) VALUES(1,1,1)")
        val root = indexed(db, peopleInsert())
        val child = indexed(db, insert("people-child", "contact_tags", "31:31", 2,
            JSONObject().put("contact_id", 1).put("tag_id", 1).put("added_at", 1)))
        assertTrue(GitHistory.previewRevert(context, root).safe)
        db.execSQL("INSERT INTO contact_tags(contact_id,tag_id,added_at) VALUES(1,2,2)")
        val sequence = scalar(db, "SELECT MAX(sequence) FROM hub_local_changes")
        assertFalse(GitHistory.previewRevert(context, child).safe)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, root) }
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "synthetic", 0, 10) }
        assertEquals("2", scalar(db, "SELECT COUNT(*) FROM contact_tags"))
        assertEquals(sequence, scalar(db, "SELECT MAX(sequence) FROM hub_local_changes"))
        assertEquals("0", scalar(db, "SELECT COUNT(reverted_by) FROM hub_git_history_index"))
        db.execSQL("DELETE FROM contact_tags WHERE contact_id=1 AND tag_id=2")
        assertTrue(GitHistory.previewRevert(context, root).safe)
        assertEquals(2, GitHistory.revertAuthorRange(context, "synthetic", 1, 1))
        assertEquals("0", scalar(db, "SELECT COUNT(*) FROM contacts"))
        assertEquals("0", scalar(db, "SELECT COUNT(*) FROM contact_tags"))
        assertEquals("2", scalar(db, "SELECT COUNT(*) FROM tags"))
        assertEquals("2", scalar(db, "SELECT COUNT(reverted_by) FROM hub_git_history_index"))
        assertEquals("31:31", ArchivedHistoryStore.event(db, child)!!.getString("row_key"))
        assertIntegrity(db)
    }

    @Test fun attributedAccountEditRejectsAbaButPreservesADisjointWrite() = mounted { context, db ->
        db.execSQL("""INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included)
            VALUES('safe','before','DKK','0',1,1),('aba','before','DKK','0',1,1)""")
        for (id in listOf("safe", "aba")) {
            val group = "causal-$id"
            // A Room refresh can clear the edit context between two standalone writes.
            db.beginTransaction()
            try {
                com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking.setEditContext(
                    db, author = "synthetic", source = "editor", groupId = group,
                )
                db.execSQL("UPDATE finance_accounts SET name='after' WHERE id=?", arrayOf(id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val edits = LocalHistoryStore.byTransaction(db, group)
            assertEquals("Expected one attributed edit for $id", 1, edits.size)
            assertEquals("synthetic", edits.single().actor)
            assertEquals(listOf("name"), edits.single().columns)
            val key = scalar(db, "SELECT hex(quote('$id'))")!!
            indexed(db, event(id).put("group_id", group).put("table", "finance_accounts").put("row_key", key)
                .put("changed_columns", JSONArray().put("name"))
                .put("before", JSONObject().put("name", "before")).put("after", JSONObject().put("name", "after")))
        }
        db.execSQL("UPDATE finance_accounts SET included=0 WHERE id='safe'")
        db.execSQL("UPDATE finance_accounts SET name='intervening' WHERE id='aba'")
        db.execSQL("UPDATE finance_accounts SET name='after' WHERE id='aba'")
        assertFalse(GitHistory.previewRevert(context, "aba").safe)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "aba") }
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "synthetic", 1234, 1234) }
        assertEquals("0", scalar(db, "SELECT COUNT(reverted_by) FROM hub_git_history_index"))
        val safePreview = GitHistory.previewRevert(context, "safe")
        assertTrue(safePreview.blockingReason, safePreview.safe)
        GitHistory.revertEvent(context, "safe")
        assertEquals("before:0", scalar(db, "SELECT name||':'||included FROM finance_accounts WHERE id='safe'"))
        assertEquals("after", scalar(db, "SELECT name FROM finance_accounts WHERE id='aba'"))
        assertIntegrity(db)
    }

    @Test fun attributedGroupRequiresAllLocalEditsBeforeReversingInOrder() = mounted { context, db ->
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('grouped','first','DKK','0',1,1)")
        val group = "causal-complete-group"
        val key = scalar(db, "SELECT hex(quote('grouped'))")!!
        db.beginTransaction()
        try {
            com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking.setEditContext(
                db, author = "synthetic", source = "editor", groupId = group,
            )
            db.execSQL("UPDATE finance_accounts SET name='middle' WHERE id='grouped'")
            db.execSQL("UPDATE finance_accounts SET name='last' WHERE id='grouped'")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val original = LocalHistoryStore.byTransaction(db, group)
        assertEquals(listOf("middle", "last"), original.map { LocalHistoryStore.payload(db, it, before = false)?.get("name") })
        fun edit(id: String, time: Long, before: String, after: String) =
            event(id).put("group_id", group).put("table", "finance_accounts").put("row_key", key)
                .put("timestamp_ms", time).put("changed_columns", JSONArray().put("name"))
                .put("before", JSONObject().put("name", before)).put("after", JSONObject().put("name", after))
        val last = indexed(db, edit("grouped-last", 2, "middle", "last"))
        assertFalse(GitHistory.previewRevert(context, last).safe)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, last) }
        assertEquals("last", scalar(db, "SELECT name FROM finance_accounts WHERE id='grouped'"))
        // The imported clock order disagrees with the local write order.
        indexed(db, edit("grouped-first", 3, "first", "middle"))
        val preview = GitHistory.previewRevert(context, last)
        assertTrue(preview.blockingReason, preview.safe)
        assertEquals(2, GitHistory.revertAuthorRange(context, "synthetic", 2, 2))
        assertEquals("first", scalar(db, "SELECT name FROM finance_accounts WHERE id='grouped'"))
        assertIntegrity(db)
    }

    @Test fun competingAuthorRevertsCompensateOneArchivedEditOnlyOnce() = mounted { context, db ->
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('race','after','DKK','0',1,1)")
        indexed(db, event("race").put("table", "finance_accounts").put("row_key", scalar(db, "SELECT hex(quote('race'))"))
            .put("changed_columns", JSONArray().put("name"))
            .put("before", JSONObject().put("name", "before")).put("after", JSONObject().put("name", "after")))
        val start = java.util.concurrent.CountDownLatch(1)
        val threads = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val attempts = (1..2).map {
                threads.submit<Boolean> {
                    start.await()
                    runCatching { GitHistory.revertAuthorRange(context, "synthetic", 1234, 1234) }.getOrNull() == 1
                }
            }
            start.countDown()
            assertEquals(1, attempts.count { it.get(15, java.util.concurrent.TimeUnit.SECONDS) })
        } finally {
            threads.shutdownNow()
        }
        assertEquals("before", scalar(db, "SELECT name FROM finance_accounts WHERE id='race'"))
        assertEquals("1", scalar(db, "SELECT COUNT(reverted_by) FROM hub_git_history_index"))
        assertEquals("1", scalar(db, "SELECT COUNT(*) FROM hub_local_changes WHERE table_name='finance_accounts' AND source='history_bulk_revert'"))
        assertIntegrity(db)
    }

    @Test fun losingTheClaimOnTheIndexRollsBackAnInverseThatAlreadyWrote() = mounted { context, db ->
        db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('claim','after','DKK','0',1,1)")
        indexed(db, event("claim").put("table", "finance_accounts").put("row_key", scalar(db, "SELECT hex(quote('claim'))"))
            .put("changed_columns", JSONArray().put("name"))
            .put("before", JSONObject().put("name", "before")).put("after", JSONObject().put("name", "after")))
        // Inject a lost marker claim after the real inverse has already written its row.
        db.execSQL("""CREATE TEMP TRIGGER claim_fixture AFTER UPDATE OF name ON finance_accounts
            WHEN OLD.id='claim' BEGIN
            UPDATE hub_git_history_index SET reverted_by='fixture-winner' WHERE id='claim';
            END""")
        val sequence = scalar(db, "SELECT MAX(sequence) FROM hub_local_changes")
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, "claim") }
        assertEquals("after", scalar(db, "SELECT name FROM finance_accounts WHERE id='claim'"))
        assertNull(scalar(db, "SELECT reverted_by FROM hub_git_history_index WHERE id='claim'"))
        assertEquals(sequence, scalar(db, "SELECT MAX(sequence) FROM hub_local_changes"))
        assertIntegrity(db)
    }

    private fun mounted(block: (Context, SupportSQLiteDatabase) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try { block(context, PersonalHubDatabase.get(context).openHelper.writableDatabase) }
        finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }

    private fun scalar(db: SupportSQLiteDatabase, sql: String): String? =
        db.query(sql).use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }

    private fun assertIntegrity(db: SupportSQLiteDatabase) = DatabaseGate.access {
        assertEquals("ok", scalar(db, "PRAGMA quick_check"))
        db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
    }

    private fun peopleInsert(): JSONObject =
        insert("people-root", "contacts", "31", 1, JSONObject().put("public_id", "fixture-person"))

    private fun insert(id: String, table: String, key: String, time: Long, row: JSONObject): JSONObject =
        event(id).put("table", table).put("row_key", key).put("timestamp_ms", time)
            .put("operation", "INSERT").put("after", row).put("changed_columns", JSONArray(row.keys().asSequence().toList()))
            .apply { remove("before") }

    @Test fun portableRestoreArchiveIsVisibleButCannotBeUndone() = assertPortableRestoreIsReadOnly(legacy = false)

    @Test fun portableRestoreProvenanceSurvivesLegacyIndexMigration() = assertPortableRestoreIsReadOnly(legacy = true)

    private fun assertPortableRestoreIsReadOnly(legacy: Boolean) = mounted { context, db ->
        val oldUri = "content://fixture.documents/old"
        val restoredUri = "content://fixture.fileprovider/restored-attachments/current"
        db.execSQL("INSERT INTO hub_resources(id,kind,title,value,persistedPermission,createdAt,updatedAt) VALUES('doc','saf_document','Fixture',?,0,1,2)", arrayOf(if (legacy) restoredUri else oldUri))
        val group = "backup_restore:fixture"
        if (!legacy) {
            db.beginTransaction()
            try {
                com.gernalix.personalhub.core.database.capsules.gitdata.GitDataTracking.setEditContext(
                    db, author = "import", source = "backup_restore", groupId = group,
                )
                db.execSQL("UPDATE hub_resources SET value=? WHERE id='doc'", arrayOf(restoredUri))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        val payload = event("portable-restore").put("author", "import").put("source", "backup_restore")
            .put("group_id", group).put("table", "hub_resources").put("row_key", scalar(db, "SELECT hex(quote('doc'))"))
            .put("changed_columns", JSONArray().put("value"))
            .put("before", JSONObject().put("value", oldUri)).put("after", JSONObject().put("value", restoredUri))
        val id = if (legacy) {
            // The retained archive outlives the old index projection and its local journal.
            preserve(db, payload)
            db.execSQL("ALTER TABLE hub_git_history_index DROP COLUMN source")
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha)
                VALUES('portable-restore',1234,'import',?,'hub_resources','UPDATE',?,'value','offline.jsonl','offline')""",
                arrayOf(group, payload.getString("row_key")))
            GitHistoryStore.install(db)
            assertEquals("unknown", scalar(db, "SELECT source FROM hub_git_history_index WHERE id='portable-restore'"))
            payload.getString("event_id")
        } else indexed(db, payload)
        assertEquals(oldUri, ArchivedHistoryStore.event(db, id)!!.getJSONObject("before").getString("value"))
        val preview = GitHistory.previewRevert(context, id)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertEvent(context, id) }
        assertFalse(preview.safe)
        assertEquals("Restored file references cannot be reverted to their original device", preview.blockingReason)
        assertThrows(IllegalArgumentException::class.java) { GitHistory.revertAuthorRange(context, "import", 1234, 1234) }
        assertEquals(restoredUri, scalar(db, "SELECT value FROM hub_resources WHERE id='doc'"))
        assertEquals("0", scalar(db, "SELECT COUNT(reverted_by) FROM hub_git_history_index"))
        if (legacy) assertEquals("unknown", scalar(db, "SELECT source FROM hub_git_history_index WHERE id='portable-restore'"))
        assertIntegrity(db)
    }

    private fun indexed(db: SupportSQLiteDatabase, payload: JSONObject): String {
        preserve(db, payload)
        val id = payload.getString("event_id")
        val columns = payload.getJSONArray("changed_columns")
        db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
            operation,row_key,changed_columns,history_path,commit_sha) VALUES(?,?,?,?,?,?,?,?,?,'offline.jsonl','offline')""",
            arrayOf<Any>(id, payload.getLong("timestamp_ms"), payload.getString("author"), payload.getString("source"),
                payload.getString("group_id"), payload.getString("table"),
                payload.getString("operation"), payload.getString("row_key"),
                (0 until columns.length()).joinToString(",") { columns.getString(it) }))
        return id
    }

    @Test fun preservedAccountEditCanBePreviewedAndUndoneOfflineWithOriginalGroup() {
        val context: Context = ApplicationProvider.getApplicationContext()
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        try {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES('archived-account','after','DKK','0',1,1)")
            val key = db.query("SELECT hex(quote('archived-account'))").use { it.moveToFirst(); it.getString(0) }
            val event = event().put("table", "finance_accounts").put("row_key", key)
                .put("changed_columns", JSONArray().put("name"))
                .put("before", JSONObject().put("name", "before")).put("after", JSONObject().put("name", "after"))
            preserve(db, event)
            db.execSQL("""INSERT INTO hub_git_history_index(id,occurred_at,author,source,group_id,table_name,
                operation,row_key,changed_columns,history_path,commit_sha) VALUES
                ('old-edit',1234,'synthetic','editor','original-group','finance_accounts','UPDATE',?,'name','unavailable.jsonl','offline')""", arrayOf(key))
            assertTrue(GitHistory.previewRevert(context, "old-edit").safe)
            GitHistory.revertEvent(context, "old-edit")
            db.query("SELECT name,currency FROM finance_accounts WHERE id='archived-account'").use {
                assertTrue(it.moveToFirst()); assertEquals("before", it.getString(0)); assertEquals("DKK", it.getString(1))
            }
            db.query("SELECT reverted_by FROM hub_git_history_index WHERE id='old-edit'").use {
                assertTrue(it.moveToFirst()); assertFalse(it.isNull(0))
            }
            assertThrows(Exception::class.java) { GitHistory.revertEvent(context, "old-edit") }
        } finally {
            PersonalHubDatabase.closeInstance()
            context.deleteDatabase(PersonalHubDatabase.DB_NAME)
        }
    }
}
