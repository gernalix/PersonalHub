package com.gernalix.personalhub.core.database.capsules.gitdata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.sync.SyncJournal
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])

class GitDataFinalValidationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Before
    fun reset() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @After
    fun cleanup() {
        PersonalHubDatabase.closeInstance()
        context.deleteDatabase(PersonalHubDatabase.DB_NAME)
    }

    @Test
    fun displayProjectionRetainsOnlyBoundedHumanValues() {
        val row = JSONObject().put("nickname", "Casa").put("notes", "before")
            .put("uuid", "technical-id").put("updated_at", 123L)
        val projected = JSONObject(requireNotNull(GitHistoryStore.projectJson(row, "notes,uuid,updated_at")))
        assertEquals("Casa", projected.getString("nickname"))
        assertEquals("before", projected.getString("notes"))
        assertFalse(projected.has("uuid"))
        assertFalse(projected.has("updated_at"))
    }

    private fun event(id: String, operation: String = "UPDATE", at: Long = 1L) = GitEditEvent(
        id = id,
        occurredAt = at,
        author = "user",
        source = "ui",
        reason = null,
        groupId = null,
        table = "finance_accounts",
        operation = operation,
        rowKey = "id",
        columns = "name",
        beforePayload = null,
        afterPayload = null,
    )

    @Test
    fun signedHistoryDetectsPayloadTampering() {
        val payload = "immutable-history".toByteArray()
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(payload)
            sign()
        }
        val document = JSONObject()
            .put("format_version", 1)
            .put("algorithm", "SHA256withECDSA")
            .put("key_alias", "test")
            .put("payload_sha256", GitDataFormat.sha256(payload))
            .put("public_key_spki_base64", Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
            .put("signature_base64", Base64.encodeToString(signature, Base64.NO_WRAP))
            .toString().toByteArray()
        assertTrue(GitDataSigner.verify(payload, document))
        assertFalse(GitDataSigner.verify("tampered".toByteArray(), document))
    }

    @Test
    fun technicalTablesNeverEmitSemanticHistoryEvents() {
        val technical = listOf(
            "snapshot",
            "snapshot_history",
            "snapshot_payloads",
            "audit_events",
            "integrity_stats",
            "ui_prefs_mirror",
            "backup_metadata",
            "global_stats_state",
            "route_distance_cache",
            "notification_state",
            "history_audit_log",
            "history_actions",
            "hub_activity_log",
        )
        technical.forEach { table ->
            val sql = GitDataTracking.trigger(table, listOf("id"), listOf("id"), "INSERT")
            assertTrue(table, sql.contains("hub_git_dirty_" + table + "_INSERT"))
            assertFalse(table, sql.contains(GitDataTracking.EVENTS_TABLE))
        }
        assertTrue(
            GitDataTracking.trigger("finance_accounts", listOf("id", "name"), listOf("id"), "UPDATE")
                .contains(GitDataTracking.EVENTS_TABLE),
        )
        assertTrue(GitHistoryStore.TABLE in SyncJournal.excluded)
        assertTrue(GitHistoryStore.FIELD_STATS_TABLE in SyncJournal.excluded)
    }
    @Test
    fun patchPreviewIsIsolatedAndApplyIsAtomicAndFailClosed() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        GitDataTracking.install(db, enqueueAll = false)
        db.execSQL(
            "INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) " +
                "VALUES('acct','Before','DKK','0',1,1)",
        )

        val patch = JSONObject()
            .put("format_version", 1)
            .put("schema_version", PersonalHubDatabase.SCHEMA_VERSION)
            .put("patch_id", "patch-1")
            .put("author", "chatgpt")
            .put(
                "operations",
                JSONArray().put(
                    JSONObject()
                        .put("op", "update")
                        .put("table", "finance_accounts")
                        .put("key", JSONObject().put("id", "acct"))
                        .put("expect", JSONObject().put("name", "Before"))
                        .put("values", JSONObject().put("name", "After")),
                ),
            )
            .toString()
            .toByteArray()
        val preview = GitPatchEngine.preview(context, patch)
        assertEquals(1, preview.updates)
        assertEquals(listOf("finance_accounts"), preview.tables)
        assertEquals("Before", scalar("SELECT name FROM finance_accounts WHERE id='acct'"))

        GitPatchEngine.apply(context, patch)
        assertEquals("After", scalar("SELECT name FROM finance_accounts WHERE id='acct'"))
        val tracked = GitDataTracking.events(db).last { it.table == "finance_accounts" }
        assertEquals("chatgpt", tracked.author)
        assertEquals("remote_patch", tracked.source)
        assertEquals("patch-1", tracked.groupId)

        assertThrows(IllegalArgumentException::class.java) { GitPatchEngine.apply(context, patch) }
        assertEquals("After", scalar("SELECT name FROM finance_accounts WHERE id='acct'"))

        val forbidden = JSONObject(String(patch))
            .put("patch_id", "forbidden")
            .put(
                "operations",
                JSONArray().put(
                    JSONObject()
                        .put("op", "insert")
                        .put("table", "hub_sync_pending")
                        .put("key", JSONObject().put("table_name", "x").put("row_key", "y"))
                        .put("values", JSONObject().put("revision", 1)),
                ),
            ).toString().toByteArray()
        assertThrows(IllegalArgumentException::class.java) { GitPatchEngine.apply(context, forbidden) }
        val badFk = JSONObject(String(patch))
            .put("patch_id", "bad-fk")
            .put(
                "operations",
                JSONArray().put(
                    JSONObject()
                        .put("op", "insert")
                        .put("table", "place_events")
                        .put("key", JSONObject().put("id", 99))
                        .put(
                            "values",
                            JSONObject()
                                .put("event_uuid", "event-99")
                                .put("session_uuid", "session-99")
                                .put("place_id", "missing-place")
                                .put("event_type", "CHECK_IN")
                                .put("timestamp", 99)
                                .put("source", "test"),
                        ),
                ),
            ).toString().toByteArray()
        assertThrows(Exception::class.java) { GitPatchEngine.apply(context, badFk) }
        assertEquals(0L, count("SELECT COUNT(*) FROM place_events WHERE id=99"))
        assertEquals(0L, count("SELECT COUNT(*) FROM pragma_foreign_key_check"))
    }

    @Test
    fun historyIndexIsIdempotentFilterableAndRebuildable() {
        val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
        GitHistoryStore.install(db)
        val first = event("first", at = 1_000)
        val second = event("second", at = 3_000)
        val meta = listOf(
            GitHistoryCommitMeta("first", "history/a.jsonl", "name"),
            GitHistoryCommitMeta("second", "history/b.jsonl", "name"),
        )
        GitHistoryStore.indexCommitted(db, listOf(first, second), meta, "sha")
        GitHistoryStore.indexCommitted(db, listOf(first, second), meta, "sha")

        assertEquals(listOf("second", "first"), GitHistoryStore.recent(db).map { it.id })
        assertEquals(2, GitHistoryStore.recent(db, author = "user").size)
        assertEquals(2L, count("SELECT COUNT(*) FROM " + GitHistoryStore.TABLE))
        assertEquals(2_000L, GitHistoryStore.averageFieldValueLifetimeMs(db))

        GitHistoryStore.markReverted(db, "second", "revert-group")
        assertEquals("revert-group", GitHistoryStore.find(db, "second")!!.revertedBy)

        db.execSQL("DELETE FROM " + GitHistoryStore.FIELD_STATS_TABLE)
        GitHistoryStore.rebuildFieldStats(db)
        assertEquals(2_000L, GitHistoryStore.averageFieldValueLifetimeMs(db))
    }

    private fun scalar(sql: String): String =
        PersonalHubDatabase.get(context).openHelper.writableDatabase.query(sql).use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }

    private fun count(sql: String): Long =
        PersonalHubDatabase.get(context).openHelper.writableDatabase.query(sql).use {
            assertTrue(it.moveToFirst())
            it.getLong(0)
        }

}
