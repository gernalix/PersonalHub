package com.gernalix.luoghi.capsules.geofence

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.gernalix.luoghi.BuildConfig
import com.gernalix.personalhub.core.database.DatabaseProfiles
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Device-local, profile-isolated diagnostic evidence, not visit history.
 * No Room writes, automatic exports, GPS requests, or scheduled work.
 * Individual records are atomic; retention is enforced on append/read.
 */
internal object GeofenceDiagnosticJournal {
    internal const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_BYTES = 32L * 1024 * 1024
    private const val MAX_RECORD_BYTES = 192 * 1024
    private const val MAX_PAGE_BYTES = 390 * 1024
    private const val ALLOCATION_OVERHEAD = 4096L
    private val kinds = setOf("coverage", "transition", "notification")
    private val pattern = Regex("(\\d{19})-(coverage|transition|notification)\\.json")
    private data class Entry(val sequence: Long, val kind: String, val file: File) {
        val bytes get() = file.length() + ALLOCATION_OVERHEAD
    }
    private data class State(val directory: File, val entries: ArrayDeque<Entry>, var last: Long, var bytes: Long)
    private val states = mutableMapOf<String, State>()
    private val lastCoverage = mutableMapOf<String, String>()
    private val failed = mutableSetOf<String>()

    private fun directory(context: Context, profile: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(profile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(context.applicationContext.noBackupFilesDir, "places-geofence-diagnostics/$hash")
    }

    private fun state(context: Context, profile: String): State {
        val dir = directory(context, profile)
        return states.getOrPut(dir.absolutePath) {
            check(dir.isDirectory || dir.mkdirs())
            val entries = dir.listFiles().orEmpty().mapNotNull { file ->
                val match = pattern.matchEntire(file.name) ?: return@mapNotNull null
                Entry(match.groupValues[1].toLong(), match.groupValues[2], file)
            }.sortedBy { it.sequence }
            State(dir, ArrayDeque(entries), entries.lastOrNull()?.sequence ?: 0L, entries.sumOf { it.bytes })
        }
    }

    private fun prune(state: State, now: Long) {
        // File mtime tracks physical writes; sequence survives wall-clock corrections.
        while (state.entries.isNotEmpty()) {
            val entry = state.entries.first()
            if (state.bytes <= MAX_BYTES && entry.file.lastModified() >= now - RETENTION_MS) break
            val bytes = entry.bytes
            if (entry.file.exists() && !entry.file.delete()) break
            state.entries.removeFirst()
            state.bytes -= bytes
        }
    }

    @Synchronized
    fun append(context: Context, profile: String, kind: String, payload: JSONObject,
        recordedAt: Long = System.currentTimeMillis()): Boolean {
        if (BuildConfig.PLAY_DISTRIBUTION || kind !in kinds) return false
        val directoryKey = directory(context, profile).absolutePath
        return try {
            val state = state(context, profile)
            val sequence = maxOf(recordedAt * 1000L, state.last + 1L)
            val row = JSONObject(payload.toString()).put("kind", kind).put("sequence", sequence.toString())
                .put("recorded_at_ms", recordedAt)
            val bytes = row.toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= MAX_RECORD_BYTES)
            val target = File(state.directory, "%019d-%s.json".format(java.util.Locale.ROOT, sequence, kind))
            val atomic = AtomicFile(target)
            val stream = atomic.startWrite()
            try { stream.write(bytes); atomic.finishWrite(stream) }
            catch (error: Exception) { atomic.failWrite(stream); throw error }
            // Tests use an explicit clock; the normal path uses the wall clock.
            check(target.isFile && target.length() == bytes.size.toLong())
            target.setLastModified(recordedAt)
            val entry = Entry(sequence, kind, target)
            state.entries.addLast(entry)
            state.last = sequence
            state.bytes += entry.bytes
            prune(state, recordedAt)
            true
        } catch (_: Exception) {
            failed += directoryKey
            Log.w("PlaceGeofence", "Diagnostic record could not be persisted")
            false
        }
    }

    @Synchronized
    fun coverage(context: Context, profile: String, payload: JSONObject, force: Boolean = false) {
        val key = directory(context, profile).absolutePath
        val signature = payload.toString()
        if (!force && lastCoverage[key] == signature) return
        if (append(context, profile, "coverage", payload)) lastCoverage[key] = signature
    }

    /** Cold callbacks only need the newest snapshot. Never fall back through a reset,
     * a failed registration or an unacknowledged attempt to an older list. */
    fun latestAcknowledgedCoverage(context: Context, profile: String, now: Long): JSONObject? {
        if (BuildConfig.PLAY_DISTRIBUTION || DatabaseProfiles.activeProfileId(context) != profile) return null
        return try {
            val file = synchronized(this) {
                val state = state(context, profile)
                if (state.directory.absolutePath in failed) return null
                state.entries.lastOrNull { it.kind == "coverage" }?.file ?: return null
            }
            JSONObject(file.readText(Charsets.UTF_8)).takeIf {
                it.optBoolean("acknowledged") && it.optLong("recorded_at_ms") >= now - RETENTION_MS
            }
        } catch (_: Exception) {
            null
        }
    }

    /** IDs in this diagnostic file are scoped to one profile and a single prompt generation. */
    fun promptKey(placeUuid: String, rowId: Long, bucket: Long) = "$placeUuid:$rowId:$bucket"

    @Synchronized
    internal fun resetCacheForTests() { states.clear(); lastCoverage.clear(); failed.clear() }

    fun cancelled(context: Context, profile: String, prompt: com.gernalix.luoghi.data.PlaceGeofenceTransitionLogEntity,
        reason: String, at: Long) = notification(context, profile, promptKey(prompt.placeUuid, prompt.id, prompt.bucket),
        "CANCELLED", at, JSONObject().put("reason", reason))

    fun notification(context: Context, profile: String, key: String, event: String, at: Long,
        fields: JSONObject = JSONObject()) {
        append(context, profile, "notification", JSONObject(fields.toString())
            .put("prompt_key", key).put("event", event).put("event_at_ms", at))
    }

    fun transition(context: Context, profile: String, placeUuid: String, name: String?,
        transition: String, outcome: String, detected: Long?, received: Long, source: String, accuracy: Double? = null,
        distance: Double? = null, processed: Long? = null) {
        append(context, profile, "transition", JSONObject()
            .put("place_uuid", placeUuid).put("place_name", name?.take(160) ?: JSONObject.NULL)
            .put("transition", transition).put("outcome", outcome)
            .put("detected_at_ms", detected ?: JSONObject.NULL).put("received_at_ms", received)
            .put("processed_at_ms", processed)
            .put("source", source).put("accuracy_m", accuracy?.takeIf { it.isFinite() } ?: JSONObject.NULL)
            .put("distance_m", distance?.takeIf { it.isFinite() } ?: JSONObject.NULL))
    }

    fun page(context: Context, profile: String, kind: String, from: Long, to: Long, query: String?,
        before: String?, limit: Int, now: Long = System.currentTimeMillis()): JSONObject {
        require(kind in kinds && limit in 1..50 && from >= 0L && from <= to)
        check(!BuildConfig.PLAY_DISTRIBUTION && profile == DatabaseProfiles.activeProfileId(context))
        val cursor = before?.toLongOrNull() ?: Long.MAX_VALUE
        require(before == null || cursor >= 0 && before == cursor.toString())
        // Do not block writes/notification delivery while parsing a large history page.
        val (entries, earliest, writeError) = synchronized(this) {
            val state = state(context, profile)
            prune(state, now)
            Triple(state.entries.toList(), state.entries.firstOrNull()?.file?.lastModified(),
                directory(context, profile).absolutePath in failed)
        }
        val floor = maxOf(from, now - RETENTION_MS)
        var damaged = 0
        fun read(entry: Entry): JSONObject? = try {
            JSONObject(entry.file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            // A concurrent retention prune is not a corrupt record.
            if (entry.file.exists()) damaged++
            null
        }
        fun events() = entries.asReversed().asSequence().filter { it.kind == kind }
            .mapNotNull(::read).filter { it.optLong("recorded_at_ms") >= now - RETENTION_MS }
        // Read one baseline, then stream coverage/transition pages instead of retaining all snapshots.
        val baseline = if (kind == "coverage" && before == null) events().firstOrNull {
            it.optLong("recorded_at_ms") < floor && it.optLong("recorded_at_ms") <= to
        } else null
        val rows = if (kind == "notification") {
            val groups = linkedMapOf<String, MutableList<JSONObject>>()
            events().forEach { row ->
                val key = row.optString("prompt_key")
                if (key.isNotBlank()) groups.getOrPut(key) { mutableListOf() }.add(row) else damaged++
            }
            groups.values.mapNotNull { summarizeNotification(it.asReversed(), now) }
                .filter { it.optLong("event_at_ms") in floor..to && matches(it, query) }
                .sortedByDescending { it.getString("sequence").toLong() }.asSequence()
        } else events().filter { it.optLong("recorded_at_ms") in floor..to && matches(it, query) }
        val result = JSONArray()
        var bytes = (baseline?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0) + 2048
        var next: String? = null
        for (row in rows) {
            if (row.getString("sequence").toLong() >= cursor) continue
            val size = row.toString().toByteArray(Charsets.UTF_8).size + 1
            if (result.length() >= limit || bytes + size > MAX_PAGE_BYTES) {
                next = result.optJSONObject(result.length() - 1)?.getString("sequence")
                break
            }
            result.put(row); bytes += size
        }
        check(profile == DatabaseProfiles.activeProfileId(context))
        return JSONObject().put("rows", result).put("next_before", next ?: JSONObject.NULL)
            .put("coverage_before_range", baseline ?: JSONObject.NULL)
            .put("retention_days", 30).put("max_bytes_per_profile", MAX_BYTES)
            .put("earliest_recorded_at_ms", earliest ?: JSONObject.NULL)
            .put("damaged_records", damaged).put("write_error_in_process", writeError)
            .put("coverage_semantics", "Last acknowledged registration, not a live platform inventory")
    }

    private fun matches(row: JSONObject, query: String?): Boolean {
        if (query.isNullOrBlank()) return true
        fun match(item: JSONObject): Boolean = listOf("place_uuid", "place_name", "name").any {
            item.optString(it).contains(query, ignoreCase = true)
        }
        if (match(row)) return true
        for (field in listOf("selected", "excluded")) {
            val list = row.optJSONArray(field) ?: continue
            for (i in 0 until list.length()) if (list.optJSONObject(i)?.let(::match) == true) return true
        }
        return false
    }

    /** Project immutable events into a per-notification view. No fabricated response on expiry. */
    internal fun summarizeNotification(events: List<JSONObject>, now: Long): JSONObject? {
        val posted = events.firstOrNull { it.optString("event") == "POSTED" }
        val attempt = events.firstOrNull { it.optString("event") == "POST_ATTEMPT" } ?: posted ?: return null
        val base = posted ?: attempt
        val expires = attempt.optLong("expires_at_ms")
        val response = events.firstOrNull { it.optString("event") == "RESPONSE" && it.optBoolean("applied") }
        val lastAnswer = events.lastOrNull { it.optString("event") == "RESPONSE" }
        val terminal = events.firstOrNull {
            it.optString("event") in setOf("DISMISSED", "CANCELLED", "POST_FAILED")
        }
        val terminalAt = terminal?.optLong("event_at_ms")
        val ignored = posted != null && expires > 0 && now >= expires && (terminalAt == null || terminalAt >= expires)
        val automatic = attempt.optBoolean("visit_recorded")
        val status = when {
            response != null -> when (response.optString("answer")) {
                "YES" -> "YES"
                "NO" -> "NO"
                "UNDO" -> "UNDONE"
                else -> "RESPONDED"
            }
            terminal?.optString("event") == "POST_FAILED" -> "POST_FAILED"
            ignored -> if (automatic) "EXPIRED" else "IGNORED"
            terminal?.optString("event") == "DISMISSED" -> "DISMISSED"
            terminal?.optString("event") == "CANCELLED" -> "CANCELLED"
            posted != null -> if (automatic) "RECORDED" else "PENDING"
            else -> "POST_UNCONFIRMED"
        }
        return JSONObject(attempt.toString())
            .put("sequence", attempt.getString("sequence"))
            .put("event_at_ms", base.optLong("event_at_ms"))
            .put("posted_at_ms", posted?.optLong("event_at_ms") ?: JSONObject.NULL)
            .put("notification_latency_ms", posted?.let {
                (it.optLong("event_at_ms") - attempt.optLong("detected_at_ms")).takeIf { delay -> delay >= 0 }
            } ?: JSONObject.NULL)
            .put("status", status)
            .put("response_at_ms", lastAnswer?.optLong("event_at_ms") ?: JSONObject.NULL)
            .put("last_answer", lastAnswer?.optString("answer") ?: JSONObject.NULL)
            .put("answer_applied", lastAnswer?.optBoolean("applied") ?: JSONObject.NULL)
            .put("resolved_at_ms", response?.optLong("event_at_ms") ?: if (ignored) expires else terminalAt ?: JSONObject.NULL)
            .put("events", JSONArray(events.takeLast(40)))
            .put("event_count", events.size)
    }
}
