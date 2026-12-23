package com.gernalix.personalhub.soldi

import android.content.Context
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Lossless archival of bank API responses inside the ONE plain SQLite personalhub.db.
 * No encryption, extra SQLite database or sidecar file. Secrets are never ingested.
 *
 * Each record is a regular hub_preferences row: namespace = opaque digest,
 * json = original provider JSON plus provenance. Existing generation triggers and
 * SAF auto-export therefore cover all the source data without a Room schema change.
 */
internal data class BankingRawArchiveRecord(val namespace: String, val json: String)
internal data class BankingRawArchivePage(
    val archiveId: String,
    val records: List<BankingRawArchiveRecord>,
    val nextCursor: Long,
    val hasMore: Boolean,
    val identityIndexed: Boolean = false,
)
internal data class BankingRawArchiveCursor(val archiveId: String?, val seq: Long, val identityIndexed: Boolean = false)

internal object BankingRawArchiveCodec {
    const val STATE_NAMESPACE = "soldi.banking.raw.cursor.v1"
    const val RECORD_PREFIX = "soldi.banking.raw.v1."

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun parsePage(body: String, after: Long): BankingRawArchivePage {
        val root = JSONObject(body)
        require(root.getString("schema") == "personalhub-banking-archive/v1")
        val archiveId = root.getString("archive_id").also {
            require(it.matches(Regex("[0-9a-f]{32}")))
        }
        val rows = root.getJSONArray("records")
        val nextCursor = root.getLong("next_cursor")
        val hasMore = root.getBoolean("has_more")
        require(after >= 0 && nextCursor >= after)
        val records = ArrayList<BankingRawArchiveRecord>(rows.length())
        var last = after
        for (index in 0 until rows.length()) {
            val record = rows.getJSONObject(index)
            val seq = record.getLong("seq")
            require(seq > last) { "Bank archive cursor did not advance" }
            last = seq
            val bank = record.getString("bank")
            require(bank == "Revolut" || bank == "Lunar")
            val accountId = record.getString("account_id")
            require(accountId.matches(Regex("[0-9a-f]{24}")))
            val kind = record.getString("kind")
            require(kind in setOf("session_account", "account_details", "balances", "transactions_page", "transaction_details"))
            val payload = record.getString("payload_json")
            val payloadSha = record.getString("sha256")
            require(payloadSha.matches(Regex("[0-9a-f]{64}")) && sha256(payload) == payloadSha) {
                "Bank archive payload digest mismatch"
            }
            val ids = if (root.optBoolean("identity_index")) record.optJSONArray("transaction_ids") else null
            if (root.optBoolean("identity_index") && kind in listOf("transactions_page", "transaction_details")) {
                requireNotNull(ids)
                for (i in 0 until ids.length()) {
                    require(ids.isNull(i) || ids.getString(i).matches(Regex("[0-9a-f]{24}")))
                }
                if (kind == "transactions_page") {
                    require(ids.length() == (runCatching { JSONObject(payload).optJSONArray("transactions")?.length() }.getOrNull() ?: 0))
                }
            }
            // Store the raw field exactly as returned; do not normalize away new fields.
            val row = JSONObject().apply {
                put("bank", bank)
                put("account_id", accountId)
                put("kind", kind)
                put("sha256", payloadSha)
                put("observed_at", record.getString("observed_at"))
                put("payload_json", payload)
                put("source_transaction_id", record.opt("source_transaction_id"))
                if (ids != null) put("transaction_ids", ids)
            }
            val sourceId = record.opt("source_transaction_id")
            require(sourceId == null || sourceId == JSONObject.NULL || sourceId is String)
            // Encode the tuple as JSON so source IDs cannot create delimiter collisions.
            val identity = org.json.JSONArray().put(bank).put(accountId).put(kind)
                .put(sourceId ?: JSONObject.NULL).put(payloadSha)
            val unique = sha256(identity.toString())
            records += BankingRawArchiveRecord(RECORD_PREFIX + unique, row.toString())
        }
        require((rows.length() == 0 && !hasMore && nextCursor == after) ||
                (rows.length() > 0 && last == nextCursor))
        return BankingRawArchivePage(archiveId, records, nextCursor, hasMore, root.optBoolean("identity_index"))
    }

    fun readCursor(body: String?): BankingRawArchiveCursor {
        if (body == null) return BankingRawArchiveCursor(null, 0L)
        val root = JSONObject(body)
        val seq = root.getLong("seq")
        require(seq >= 0L)
        val id = root.optString("archive_id").takeIf { it.isNotBlank() }
        return BankingRawArchiveCursor(id, seq, root.optBoolean("identity_index"))
    }
}

internal class BankingRawArchiveStore(context: Context) {
    private val app = context.applicationContext

    fun cursor(): BankingRawArchiveCursor = DatabaseGate.access {
        val db = PersonalHubDatabase.get(app).openHelper.readableDatabase
        val data = db.query("SELECT json FROM hub_preferences WHERE namespace=?",
            arrayOf(BankingRawArchiveCodec.STATE_NAMESPACE)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        BankingRawArchiveCodec.readCursor(data)
    }

    fun count(): Long = DatabaseGate.access {
        val db = PersonalHubDatabase.get(app).openHelper.readableDatabase
        db.query("SELECT COUNT(*) FROM hub_preferences WHERE namespace LIKE ?",
            arrayOf(BankingRawArchiveCodec.RECORD_PREFIX + "%")).use {
            it.moveToFirst()
            it.getLong(0)
        }
    }

    fun records(database: PersonalHubDatabase = PersonalHubDatabase.get(app)): List<BankingRawArchiveRecord> = DatabaseGate.access {
        val db = database.openHelper.readableDatabase
        db.query("SELECT namespace,json FROM hub_preferences WHERE namespace LIKE ?",
            arrayOf(BankingRawArchiveCodec.RECORD_PREFIX + "%")).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(BankingRawArchiveRecord(cursor.getString(0), cursor.getString(1)))
            }
        }
    }

    /** Atomic records+cursor commit: crashes cannot skip any unsaved records. */
    fun save(page: BankingRawArchivePage): Long = DatabaseGate.access {
        val db = PersonalHubDatabase.get(app).openHelper.writableDatabase
        db.beginTransaction()
        try {
            // Entries are content-addressed: never replace an old provider reply.
            page.records.forEach { record ->
                db.execSQL("INSERT OR IGNORE INTO hub_preferences(namespace,json) VALUES(?,?)",
                    arrayOf(record.namespace, record.json))
                if (page.identityIndexed && JSONObject(record.json).has("transaction_ids")) {
                    val ids = JSONObject(record.json).getJSONArray("transaction_ids")
                    db.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(record.namespace)).use { cursor ->
                        check(cursor.moveToFirst())
                        val existing = JSONObject(cursor.getString(0))
                        if (existing.optJSONArray("transaction_ids")?.toString() != ids.toString()) {
                            existing.put("transaction_ids", ids)
                            db.execSQL("UPDATE hub_preferences SET json=? WHERE namespace=?", arrayOf(existing.toString(), record.namespace))
                        }
                    }
                }
            }
            val next = JSONObject().put("archive_id", page.archiveId)
                .put("seq", page.nextCursor).put("identity_index", page.identityIndexed)
            db.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
                arrayOf(BankingRawArchiveCodec.STATE_NAMESPACE, next.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        page.nextCursor
    }

    /**
     * Read the backend archive only; never triggers an Enable Banking refresh.
     * Existing rows survive server archive rebuilds because namespaces are stable.
     */
    fun sync(fetch: (String) -> String) = synchronized(syncLock) {
        var current = cursor()
        var resets = 0
        // A bounded batch can always resume from the last committed page.
        repeat(200) {
            val page = BankingRawArchiveCodec.parsePage(
                fetch("/archive?after=${current.seq}&limit=100"), current.seq)
            if (current.archiveId != null && current.archiveId != page.archiveId) {
                check(++resets <= 3) { "Bank archive changed repeatedly" }
                current = BankingRawArchiveCursor(page.archiveId, 0L)
                // Request cursor zero on the next iteration. Do not persist a
                // newer server identity before fetching its first page.
                return@repeat
            }
            if (page.identityIndexed && !current.identityIndexed && current.seq > 0) {
                // Re-read old responses once to backfill exact transaction identities.
                current = BankingRawArchiveCursor(page.archiveId, 0L, true)
                return@repeat
            }
            save(page)
            current = BankingRawArchiveCursor(page.archiveId, page.nextCursor, page.identityIndexed)
            if (!page.hasMore) return@synchronized
        }
        error("Bank archive batch limit reached; resume from saved cursor")
    }

    private companion object {
        // Multiple screens/repository instances share one cursor writer.
        val syncLock = Any()
    }
}
