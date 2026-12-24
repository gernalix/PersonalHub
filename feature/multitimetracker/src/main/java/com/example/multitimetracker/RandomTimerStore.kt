package com.example.multitimetracker

import androidx.core.content.edit
import android.content.Context
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.model.SessionUi
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import org.json.JSONArray
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryChange

/** A notification identifies one finished run, never the latest row or a truncated Android ID. */
internal data class RandomTimerQuestion(val sessionId: Long, val deadlineMs: Long) {
    // Resolve again before acting. An explicit tap can reopen a dismissed question,
    // but cannot answer a replaced, deleted, reopened or already answered session.
    fun resolve(context: Context, profileId: String, onPending: (SessionUi) -> Unit = {}): SessionUi? =
        DatabaseGate.accessIfOpen {
            if (sessionId <= 0 || DatabaseProfiles.activeProfileId(context) != profileId) return@accessIfOpen null
            val row = DefaultSessionCore(context).readSessionById(sessionId) ?: return@accessIfOpen null
            if (row.endMs != deadlineMs || row.expectedEndMs != deadlineMs) return@accessIfOpen null
            RandomTimerStore.unansweredCompletedSession(context, listOf(row))?.also(onPending)
        }
}

object RandomTimerStore {
    private const val PREFS = "random_timer_runs"
    private const val KEY_IDS = "ids"
    private const val KEY_TARGET_PREFIX = "target_"
    private const val KEY_ANSWERED_PREFIX = "answered_"

    private fun portableChoice(key: String, value: Any?): Boolean = when {
            key == KEY_IDS -> value is Set<*>
            key.startsWith(KEY_TARGET_PREFIX) -> value is Int
            key.startsWith(KEY_ANSWERED_PREFIX) -> value is Boolean
            else -> false
        }

    // Legacy session IDs belong to Personal; a different database may reuse the same numbers.
    private fun preferences(context: Context): android.content.SharedPreferences =
        if (DatabaseProfiles.activeProfileId(context) == DatabaseProfiles.DEFAULT_PROFILE_ID)
            DatabasePreferences.fromLegacy(context, PREFS, ::portableChoice)
        else DatabasePreferences(context, PREFS)

    internal fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        if (snapshot.profileId == DatabaseProfiles.DEFAULT_PROFILE_ID)
            snapshot.seedLegacyPreferences(context, PREFS, ::portableChoice)
        else snapshot.seedPreferences(PREFS) { emptyMap<String, Any?>() }
    }

    internal fun migrateForBackup(context: Context) { preferences(context) }

    fun saveRun(context: Context, sessionId: Long, targetMinutes: Int) {
        preferences(context)
        DatabaseGate.access {
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            db.beginTransaction()
            try { saveRun(db, sessionId, targetMinutes.coerceAtLeast(1)); db.setTransactionSuccessful() }
            finally { db.endTransaction() }
        }
    }

    internal fun namespaceImage(db: SupportSQLiteDatabase): JSONObject =
        db.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(PREFS)).use {
            JSONObject().put("present", it.moveToFirst()).also { image ->
                image.put("value", if (image.getBoolean("present")) JSONObject(it.getString(0)) else JSONObject.NULL)
            }
        }

    internal fun writeNamespaceImage(db: SupportSQLiteDatabase, image: JSONObject) {
        check(db.inTransaction())
        if (image.getBoolean("present")) db.execSQL("INSERT INTO hub_preferences(namespace,json) VALUES(?,?) ON CONFLICT(namespace) DO UPDATE SET json=excluded.json",
            arrayOf(PREFS, image.getJSONObject("value").toString()))
        else db.execSQL("DELETE FROM hub_preferences WHERE namespace=?", arrayOf(PREFS))
        check(namespaceImage(db).toString() == image.toString()) { "Random run state did not persist" }
    }

    internal fun requireNamespaceHistory(db: SupportSQLiteDatabase, journal: List<LocalHistoryChange>, before: JSONObject, after: JSONObject) {
        val changes = journal.filter { it.table == "hub_preferences" }
        check(changes.size == 1) { "Random run history is incomplete" }
        val change = changes.single()
        val key = requireNotNull(change.afterKey)
        require(LocalHistoryStore.decodeValues(key) == listOf(PREFS))
        val old = LocalHistoryStore.payload(db, change, true)
        val new = requireNotNull(LocalHistoryStore.payload(db, change, false))
        require(after.getBoolean("present"))
        fun image(value: Any?) = JSONObject(value as String).toString()
        if (before.getBoolean("present")) {
            require(change.operation == "UPDATE" && change.beforeKey == key && change.columns == listOf("json") &&
                old?.keys == setOf("json") && new.keys == setOf("json"))
            require(image(old["json"]) == before.getJSONObject("value").toString())
        } else require(change.operation == "INSERT" && change.beforeKey == null && old == null &&
            before.isNull("value") && new.keys == setOf("namespace", "json") && new["namespace"] == PREFS)
        require(image(new["json"]) == after.getJSONObject("value").toString())
        require(namespaceImage(db).toString() == after.toString())
        require(!db.query("SELECT 1 FROM hub_local_changes WHERE table_name='hub_preferences' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
            arrayOf<Any>(change.sequence, key, key)).use { it.moveToFirst() })
    }

    private fun namespaceKey(db: SupportSQLiteDatabase): String {
        val key = db.query("SELECT 't' || hex(CAST(? AS BLOB))", arrayOf(PREFS)).use { it.moveToFirst(); it.getString(0) }
        require(LocalHistoryStore.decodeValues(key) == listOf(PREFS))
        return key
    }

    internal fun namespaceAnchor(db: SupportSQLiteDatabase): JSONObject {
        val key = namespaceKey(db)
        val sequence = db.query("SELECT COALESCE(MAX(sequence),0) FROM hub_local_changes").use { it.moveToFirst(); it.getLong(0) }
        return JSONObject().put("format", LocalHistoryStore.FORMAT_VERSION).put("key", key)
            .put("sequence", sequence).put("image", namespaceImage(db))
    }

    internal fun requireNamespaceAnchor(db: SupportSQLiteDatabase, anchor: JSONObject, firstOwnedSequence: Long) {
        require(anchor.keys().asSequence().toSet() == setOf("format", "key", "sequence", "image"))
        require(anchor.getInt("format") == LocalHistoryStore.FORMAT_VERSION && anchor.getString("key") == namespaceKey(db))
        val sequence = anchor.getLong("sequence")
        require(sequence >= 0 && sequence < firstOwnedSequence)
        require(anchor.getJSONObject("image").getBoolean("present") && namespaceImage(db).toString() == anchor.getJSONObject("image").toString())
        require(!db.query("SELECT 1 FROM hub_local_changes WHERE table_name='hub_preferences' AND sequence>? AND (before_key=? OR after_key=?) LIMIT 1",
            arrayOf<Any>(sequence, anchor.getString("key"), anchor.getString("key"))).use { it.moveToFirst() })
    }

    // Legacy row edits have no owner context. Recover their Random state from
    // the existing preference journal; never invent an anchor at Undo time.
    // true = proved unchanged Random, false = ordinary at both boundaries;
    // a changed/unknown Random state throws so callers cannot treat it as ordinary.
    internal fun historyRunUnchanged(db: SupportSQLiteDatabase, sessionId: Long, firstSequence: Long): Boolean {
        val key = namespaceKey(db)
        fun boundary(before: Boolean): LocalHistoryChange? = db.query(
            "SELECT sequence,transaction_id FROM hub_local_changes WHERE table_name='hub_preferences' AND (before_key=? OR after_key=?) AND sequence${if (before) "<" else ">="}? ORDER BY sequence ${if (before) "DESC" else "ASC"} LIMIT 1",
            arrayOf<Any>(key, key, firstSequence)).use { cursor ->
            if (!cursor.moveToFirst()) null else LocalHistoryStore.byTransaction(db, cursor.getString(1)).single { it.sequence == cursor.getLong(0) }
        }
        val prior = boundary(true)
        val later = boundary(false)
        val boundaryRow = prior ?: later
        val payload = boundaryRow?.let { LocalHistoryStore.payload(db, it, prior == null) }
        val historical = payload?.get("json")?.let { JSONObject(it as String) }
        val current = readRuns(db)
        val wasRandom = historical?.let { containsRun(it, sessionId) } == true
        val isRandom = containsRun(current, sessionId)
        if (!wasRandom && !isRandom) return false
        require(wasRandom && isRandom && prior != null && later == null) { "Random state changed or lacks historical proof" }
        require(historical.toString() == current.toString()) { "Random state differs from its history" }
        return true
    }

    internal fun saveRun(db: SupportSQLiteDatabase, sessionId: Long, targetMinutes: Int) {
        check(db.inTransaction())
        require(sessionId > 0 && targetMinutes > 0)
        val runs = readRuns(db)
        val ids = (if (runs.has(KEY_IDS)) runs.getJSONArray(KEY_IDS) else null)?.let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }.orEmpty() + sessionId.toString()
        runs.put(KEY_IDS, JSONArray(ids.sorted())).put(KEY_TARGET_PREFIX + sessionId, targetMinutes)
            .put(KEY_ANSWERED_PREFIX + sessionId, false)
        writeNamespaceImage(db, JSONObject().put("present", true).put("value", runs))
    }

    fun randomSessionIds(context: Context): Set<Long> =
        preferences(context)
            .getStringSet(KEY_IDS, emptySet()).orEmpty()
            .mapNotNullTo(linkedSetOf()) { it.toLongOrNull() }

    fun isRandomSession(context: Context, sessionId: Long): Boolean =
        sessionId.toString() in preferences(context)
            .getStringSet(KEY_IDS, emptySet()).orEmpty()

    // Read the already migrated active database without seeding legacy preferences
    // while a session owner or History eligibility check is in progress.
    private fun readRuns(db: SupportSQLiteDatabase): JSONObject =
        db.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(PREFS)).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
        }

    private fun containsRun(runs: JSONObject, sessionId: Long): Boolean {
        if (!runs.has(KEY_IDS)) return false
        val ids = runs.getJSONArray(KEY_IDS)
        return (0 until ids.length()).any { ids.getString(it) == sessionId.toString() }
    }

    internal fun isRandomSession(db: SupportSQLiteDatabase, sessionId: Long): Boolean = containsRun(readRuns(db), sessionId)

    internal fun expectedEndMs(db: SupportSQLiteDatabase, sessionId: Long, startMs: Long): Long? {
        val runs = readRuns(db)
        if (!containsRun(runs, sessionId)) return null
        val minutes = runs.opt(KEY_TARGET_PREFIX + sessionId)
        require(minutes is Int && minutes > 0) { "Unknown Random Timer duration" }
        return Math.addExact(startMs, minutes.toLong() * 60_000L)
    }

    fun targetMinutes(context: Context, sessionId: Long): Int? {
        if (!isRandomSession(context, sessionId)) return null
        val value = preferences(context)
            .getInt(KEY_TARGET_PREFIX + sessionId, -1)
        return value.takeIf { it > 0 }
    }

    fun unansweredCompletedSession(context: Context, sessions: List<SessionUi>): SessionUi? {
        val prefs = preferences(context)
        val randomIds = prefs.getStringSet(KEY_IDS, emptySet()).orEmpty()
        return sessions.firstOrNull { session ->
            if (session.endMs == null || session.deletedAtMs != null ||
                session.id.toString() !in randomIds ||
                prefs.getBoolean(KEY_ANSWERED_PREFIX + session.id, false)
            ) return@firstOrNull false

            // Legacy preferences can contain stale session IDs. Confirm the
            // stored Random duration against the deadline carried by the row.
            val minutes = prefs.getInt(KEY_TARGET_PREFIX + session.id, 0)
            val durationMs = minutes * 60_000L
            minutes > 0 && session.startMs <= Long.MAX_VALUE - durationMs &&
                session.expectedEndMs == session.startMs + durationMs
        }
    }

    // This is a device-local dialog preference. The run and its history remain unanswered.
    internal fun resultToPrompt(context: Context, sessions: List<SessionUi>): SessionUi? {
        val latest = sessions.asSequence()
            .filter { it.endMs != null && it.deletedAtMs == null }
            .maxWithOrNull(compareBy<SessionUi> { it.endMs }.thenBy { it.id }) ?: return null
        if (dismissedResults(context).getString(latest.id.toString(), null) == resultCompletion(latest)) {
            return null
        }
        return unansweredCompletedSession(context, listOf(latest))
    }

    internal fun dismissResult(context: Context, session: SessionUi) {
        dismissedResults(context).edit {
            putString(session.id.toString(), resultCompletion(session))
        }
    }

    private fun dismissedResults(context: Context) = context.getSharedPreferences(
        "random_timer_dismissals_" + DatabaseProfiles.activeProfileId(context),
        Context.MODE_PRIVATE,
    )

    private fun resultCompletion(session: SessionUi) =
        "${session.startMs}:${session.expectedEndMs}:${session.endMs}"

    fun markAnswered(context: Context, sessionId: Long) {
        preferences(context)
            .edit {
                putBoolean(KEY_ANSWERED_PREFIX + sessionId, true)
            }
    }
}
