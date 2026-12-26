package com.gernalix.common.backup

import com.gernalix.common.storage.EpochMillis

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class BackupVersion(val name: String, val identity: String, val createdAtMs: Long,
    val bytes: Long, val sha256: String, val recoveryGroup: String)

/** Pure selection. Minimum recovery copies take priority over the soft storage budget. */
internal object BackupRetentionPolicy {
    const val HOUR_MS = 60 * 60 * 1000L
    const val DAY_MS = 24 * HOUR_MS
    const val BUDGET_BYTES = 512L * 1024 * 1024

    fun mandatory(records: List<BackupVersion>): Set<String> = buildSet {
        records.takeLast(2).forEach { add(it.identity) }
        records.asReversed().distinctBy { it.recoveryGroup }.forEach { add(it.identity) }
    }

    fun retain(records: List<BackupVersion>, now: Long, budget: Long = BUDGET_BYTES): Set<String> {
        require(budget >= 0)
        // A backward clock correction must not make valid history appear expired.
        if (records.any { it.createdAtMs > now }) return records.map { it.identity }.toSet()
        val keep = mandatory(records).toMutableSet()
        var used = records.filter { it.identity in keep }.fold(0L) { sum, record -> Math.addExact(sum, record.bytes) }
        fun add(record: BackupVersion) {
            if (record.identity !in keep && used <= budget && record.bytes <= budget - used) {
                keep += record.identity; used += record.bytes
            }
        }
        val newest = records.asReversed()
        newest.filter { it.createdAtMs / DAY_MS >= now / DAY_MS - 29 }
            .distinctBy { it.createdAtMs / DAY_MS }.forEach(::add)
        newest.filter { it.createdAtMs / HOUR_MS >= now / HOUR_MS - 23 }
            .distinctBy { it.createdAtMs / HOUR_MS }.forEach(::add)
        return keep
    }

    fun automaticInterval(bytes: Long): Long = if (bytes >= BUDGET_BYTES) DAY_MS else
        (bytes.coerceAtLeast(0) * DAY_MS / BUDGET_BYTES).coerceIn(15 * 60 * 1000L, DAY_MS)
}

/** Receipts for this app's verified publications only, partitioned by SAF destination. */
internal object BackupVersionInventory {
    const val MAX_RECORDS = 4096
    private val namePattern = Regex("[a-z][a-z0-9._]*-copy-[0-9]{1,19}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.bundle\\.(age|zip)")
    private val digestPattern = Regex("[0-9a-f]{64}")
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun key(folder: String) = "bundle_versions_${digest(folder.toByteArray())}"
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("local_transfer", 0)
    fun warning(context: Context, folder: String) = preferences(context).getBoolean(key(folder) + "_pending", false)
    fun recoveryGroup(choice: BackupExportChoice) = if (choice.mode == BackupProtectionMode.PLAINTEXT) "plaintext"
        else digest(requireNotNull(choice.recipient).toByteArray())

    private fun validate(records: List<BackupVersion>) {
        require(records.size <= MAX_RECORDS && records.map { it.identity }.distinct().size == records.size)
        require(records.map { it.name }.distinct().size == records.size)
        records.forEach {
            require(namePattern.matches(it.name) && it.identity.isNotBlank() && it.identity.length <= 4096 && it.createdAtMs >= 0)
            require(it.bytes in 1..(ArchiveCodec.MAX_BYTES + 64 * 1024 * 1024) && digestPattern.matches(it.sha256))
            require(it.recoveryGroup == "plaintext" || digestPattern.matches(it.recoveryGroup))
            require((it.recoveryGroup == "plaintext") == it.name.endsWith(".zip"))
        }
    }

    fun load(context: Context, folder: String): List<BackupVersion> {
        val raw = preferences(context).getString(key(folder), null) ?: return emptyList()
        require(raw.length <= 4 * 1024 * 1024) { "Backup inventory is too large" }
        val root = JSONObject(raw)
        require(root.getInt("version") == 1)
        val array = root.getJSONArray("files")
        require(array.length() <= MAX_RECORDS)
        return (0 until array.length()).map { i -> array.getJSONObject(i).let {
            BackupVersion(it.getString("name"), it.getString("identity"), EpochMillis.requireInteger(it.get("createdAtMs")),
                it.getLong("bytes"), it.getString("sha256"), it.getString("group"))
        } }.also(::validate)
    }

    fun store(editor: SharedPreferences.Editor, folder: String, records: List<BackupVersion>, pending: Boolean): SharedPreferences.Editor {
        validate(records)
        val array = JSONArray()
        records.forEach { array.put(JSONObject().put("name", it.name).put("identity", it.identity)
            .put("createdAtMs", it.createdAtMs).put("bytes", it.bytes).put("sha256", it.sha256).put("group", it.recoveryGroup)) }
        val raw = JSONObject().put("version", 1).put("files", array).toString()
        require(raw.length <= 4 * 1024 * 1024)
        return editor.putString(key(folder), raw).putBoolean(key(folder) + "_pending", pending)
    }

    /** A failed cleanup never revokes the already committed successful backup receipt. */
    fun prune(context: Context, folder: String, publisher: ExportPublisher,
        records: List<BackupVersion>, now: Long) {
        val keep = BackupRetentionPolicy.retain(records, now)
        val candidates = records.filter { it.identity !in keep }
        val removed = mutableSetOf<String>()
        var complete = true
        fun verified(record: BackupVersion): ExportFile? {
            check(record.name.startsWith(context.packageName + "-copy-"))
            val document = publisher.open(record.identity) ?: return null
            check(document.name == record.name) { "Backup identity was reused" }
            val actual = publisher.openRead(document).use { backupSha256(it, record.bytes) }
            check(actual?.joinToString("") { "%02x".format(it) } == record.sha256) { "Backup bytes changed" }
            return document
        }
        try {
            if (candidates.isNotEmpty()) {
                records.filter { it.identity in BackupRetentionPolicy.mandatory(records) }.forEach {
                    check(verified(it) != null) { "A required recovery copy is missing" }
                }
                candidates.forEach { record ->
                    val document = verified(record)
                    if (document == null || document.delete()) removed += record.identity
                    else complete = false
                }
            }
        } catch (error: CancellationException) { complete = false; throw error }
        catch (_: Exception) { complete = false }
        finally {
            // A crash or failed commit leaves the earlier pending marker and full receipts;
            // a later pass can reconcile documents already deleted without guessing by name.
            runCatching { check(store(preferences(context).edit(), folder,
                records.filterNot { it.identity in removed }, pending = !complete).commit()) }
        }
    }
}
