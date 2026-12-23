package com.example.multitimetracker.hub

import android.content.Context
import android.content.Intent
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.requireTimedSessionExpectation
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryChange
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import kotlinx.coroutines.CancellationException
import java.nio.charset.CharacterCodingException

/** Owner-recorded start/stop with proved absent/declined external effects, closed-session
 * edits/deletions, named running renames/clock edits and owner-recorded chain stop.
 * Owner-recorded first naming/tag edits/deletions also use their domain policy; other chain commands remain separate. */
object TimerHistoryUndo {
    const val ACTION_SESSIONS_CHANGED = "com.gernalix.personalhub.timer.HISTORY_SESSIONS_CHANGED"
    const val EXTRA_TRANSITION_UNDONE = "timer_session_transition_undone"
    private val sessionColumns = setOf("title", "start_ms", "end_ms", "expected_end_ms", "updated_at_ms")

    fun available(db: SupportSQLiteDatabase, transaction: String): Boolean = try { eligible(db, transaction) }
    catch (_: IllegalArgumentException) { false }
    catch (_: IllegalStateException) { false }
    catch (_: CharacterCodingException) { false }
    catch (_: org.json.JSONException) { false }

    private fun eligible(db: SupportSQLiteDatabase, transaction: String): Boolean {
        if (com.example.multitimetracker.persistence.SessionTransitionUndo.available(db, transaction)) return true
        if (com.example.multitimetracker.persistence.ChainDefinitionTransitions.available(db, transaction)) return true
        if (com.example.multitimetracker.persistence.ChainRunTransitions.available(db, transaction)) return true
        val events = MutationEventStore.byTransaction(db, transaction)
        if (events.isEmpty() || events.any { event ->
            event.actorType != "user" || when (event.actorSource) {
                "timer_session_edit" -> event.eventType !in setOf("timer.session.updated", "timer.session.tag_added", "timer.session.tag_removed")
                "timer_session_delete" -> event.eventType != "timer.session.updated"
                else -> true
            }
        }) return false
        return affected(db, LocalHistoryStore.byTransaction(db, transaction)) != null
    }

    suspend fun undo(context: Context, database: PersonalHubDatabase, transaction: String): Boolean {
        if (PersonalHubDatabase.get(context) !== database) return false
        if (com.example.multitimetracker.persistence.SessionTransitionUndo.available(database.openHelper.readableDatabase, transaction)) {
            return try {
                val result = com.example.multitimetracker.persistence.SessionTransitionUndo.commit(context, database, transaction) ?: return false
                try { com.example.multitimetracker.persistence.SessionTransitionUndo.completeRuntime(context, result) }
                finally { context.sendBroadcast(Intent(ACTION_SESSIONS_CHANGED).putExtra(EXTRA_TRANSITION_UNDONE, true).setPackage(context.packageName)) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                android.util.Log.w("TimerHistoryUndo", "Session inverse could not complete", error)
                false
            }
        }
        if (com.example.multitimetracker.persistence.ChainDefinitionTransitions.available(database.openHelper.readableDatabase, transaction)) {
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.example.multitimetracker.persistence.ChainDefinitionTransitions.undo(context, database, transaction)
            }
        }
        if (com.example.multitimetracker.persistence.ChainRunTransitions.available(database.openHelper.readableDatabase, transaction)) {
            return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.example.multitimetracker.persistence.ChainRunTransitions.undo(context, database, transaction)
            }
        }
        var ids = emptySet<Long>()
        var runningIds = emptySet<Long>()
        var deletedIds = emptySet<Long>()
        val success = try {
            LocalHistoryUndoEngine.undoAuthorized(database, transaction,
                authorize = { db, rows ->
                    if (!available(db, transaction)) false else {
                        val targets = affected(db, rows)
                        if (targets == null) false else {
                            ids = targets
                            deletedIds = if (rows.all { it.source == "timer_session_delete" }) targets else emptySet()
                            runningIds = targets.filter { id ->
                                db.query("SELECT 1 FROM sessions WHERE id=? AND end_ms IS NULL", arrayOf(id)).use { it.moveToFirst() }
                            }.toSet()
                            val last = rows.maxOf { it.sequence }
                            targets.all { id ->
                                val key = rows.first { it.table == "sessions" && key(it.afterKey) == id }.afterKey!!
                                !db.query("SELECT 1 FROM hub_local_changes WHERE sequence>? AND ((table_name='sessions' AND (before_key=? OR after_key=?)) OR (table_name='session_tags' AND (before_key LIKE ? OR after_key LIKE ?))) LIMIT 1",
                                    arrayOf<Any?>(last, key, key, "$key:%", "$key:%")).use { it.moveToFirst() }
                            }
                        }
                    }
                },
                verifyRestored = { db ->
                    val tags = SnapshotStore.readHistoryTags(db)
                    val valid = ids.all { id ->
                        db.query("SELECT start_ms,end_ms,expected_end_ms,deleted_at_ms FROM sessions WHERE id=?", arrayOf(id)).use { c ->
                            if (!c.moveToFirst() || !c.isNull(3) || c.isNull(1) != (id in runningIds) ||
                                (!c.isNull(1) && c.getLong(1) < c.getLong(0))) false
                            else {
                                val tagIds = db.query("SELECT tag_id FROM session_tags WHERE session_id=?", arrayOf(id)).use { links ->
                                    buildSet { while (links.moveToNext()) add(links.getLong(0)) }
                                }
                                tagIds.all { tagId -> tags.any { it.id == tagId && !it.isDeleted } } &&
                                    (if (c.isNull(2)) null else c.getLong(2)) == (RandomTimerStore.expectedEndMs(db, id, c.getLong(0)) ?: requireTimedSessionExpectation(tagIds, tags, c.getLong(0)))
                            }
                        }
                    }
                    if (valid) for (id in deletedIds) {
                        // Same Room transaction: a binding failure rolls back row, markers
                        // and lifecycle together. No Android runtime effect before commit.
                        HubContextRuntime.canonicalLifecycleChangedIfInitialized(HubEntityRef("timer", "session", id.toString()))
                    }
                    valid
                })
        } catch (error: CancellationException) { throw error }
        catch (_: IllegalArgumentException) { false }
        catch (_: IllegalStateException) { false }
        catch (_: CharacterCodingException) { false }
        catch (_: org.json.JSONException) { false }
        if (success) context.sendBroadcast(Intent(ACTION_SESSIONS_CHANGED).setPackage(context.packageName))
        return success
    }

    private fun key(value: String?): Long? = value?.let(LocalHistoryStore::decodeValues)?.singleOrNull() as? Long

    private fun affected(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Set<Long>? {
        val ids = if (rows.isNotEmpty() && rows.all { it.source == "timer_session_delete" }) deleted(db, rows) else edited(db, rows)
        return ids?.takeIf { targets -> targets.all { randomCompatible(db, rows, it) } }
    }

    private fun randomCompatible(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>, id: Long): Boolean {
        if (!RandomTimerStore.historyRunUnchanged(db, id, rows.minOf { it.sequence })) return true
        val changes = rows.filter { it.table == "sessions" && key(it.afterKey) == id }
        if (changes.size != 1) return false
        val change = changes.single()
        val before = LocalHistoryStore.payload(db, change, true) ?: return false
        val last = rows.maxOf { it.sequence }
        val rowKey = requireNotNull(change.afterKey)
        if (db.query("SELECT 1 FROM hub_local_changes WHERE sequence>? AND ((table_name='sessions' AND (before_key=? OR after_key=?)) OR (table_name='session_tags' AND (before_key LIKE ? OR after_key LIKE ?))) LIMIT 1",
                arrayOf<Any>(last, rowKey, rowKey, "$rowKey:%", "$rowKey:%")).use { it.moveToFirst() }) return false
        return db.query("SELECT start_ms,end_ms,expected_end_ms FROM sessions WHERE id=?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return@use false
            val start = if ("start_ms" in before) before["start_ms"] as? Long ?: return@use false else c.getLong(0)
            val expected = if ("expected_end_ms" in before) before["expected_end_ms"] as? Long else if (c.isNull(2)) null else c.getLong(2)
            val beforeEnd = if ("end_ms" in before) before["end_ms"] as? Long else if (c.isNull(1)) null else c.getLong(1)
            // Generic legacy edits cannot prove a stop/reopen's external effects.
            if (c.isNull(1) != (beforeEnd == null)) return@use false
            if (expected != RandomTimerStore.expectedEndMs(db, id, start) ||
                (if (c.isNull(2)) null else c.getLong(2)) != RandomTimerStore.expectedEndMs(db, id, c.getLong(0))) return@use false
            !c.isNull(1) || (expected != null && expected > System.currentTimeMillis() && c.getLong(2) > System.currentTimeMillis())
        }
    }

    private fun deleted(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Set<Long>? {
        val ids = linkedSetOf<Long>()
        for (row in rows) {
            if (row.actor != "user" || row.source != "timer_session_delete" || row.revertedBy != null ||
                row.table != "sessions" || row.operation != "UPDATE" || row.beforeKey != row.afterKey ||
                "deleted_at_ms" !in row.columns || row.columns.any { it !in setOf("deleted_at_ms", "updated_at_ms") }) return null
            val id = key(row.afterKey) ?: return null
            val before = LocalHistoryStore.payload(db, row, true) ?: return null
            if (!before.containsKey("deleted_at_ms") || before["deleted_at_ms"] != null) return null
            db.query("SELECT start_ms,end_ms,deleted_at_ms FROM sessions WHERE id=?", arrayOf(id)).use { c ->
                if (!c.moveToFirst() || c.isNull(1) || c.isNull(2) || c.getLong(1) < c.getLong(0)) return null
            }
            ids += id
        }
        return ids.takeIf { it.isNotEmpty() }
    }

    private fun edited(db: SupportSQLiteDatabase, rows: List<LocalHistoryChange>): Set<Long>? {
        if (rows.isEmpty() || rows.any { it.actor != "user" || it.source != "timer_session_edit" || it.revertedBy != null }) return null
        val sessions = rows.filter { it.table == "sessions" }
        val running = mutableSetOf<Long>()
        val ids = sessions.map { row ->
            if (row.operation != "UPDATE" || row.beforeKey != row.afterKey || row.columns.isEmpty() || !sessionColumns.containsAll(row.columns)) return null
            val id = key(row.afterKey) ?: return null
            db.query("SELECT start_ms,end_ms,deleted_at_ms,title FROM sessions WHERE id=?", arrayOf(id)).use { c ->
                if (!c.moveToFirst() || !c.isNull(2)) return null
                if (c.isNull(1)) {
                    val rename = "title" in row.columns && row.columns.all { it in setOf("title", "updated_at_ms") }
                    val clockEdit = "start_ms" in row.columns && row.columns.all {
                        it in setOf("start_ms", "expected_end_ms", "updated_at_ms")
                    }
                    if (rename) {
                        // First naming can emit ON_START; an already-named rename cannot.
                        val beforeTitle = LocalHistoryStore.payload(db, row, true)?.get("title") as? String ?: return null
                        if (beforeTitle.isBlank() || c.getString(3).isNullOrBlank()) return null
                    } else if (clockEdit) {
                        // The chronology editor only emits ON_STOP when end_ms becomes non-null.
                        // Keeping end_ms unchanged/null does not start, stop or advance a chain.
                        if (LocalHistoryStore.payload(db, row, true)?.get("start_ms") !is Long) return null
                    } else return null
                    running += id
                } else {
                    val before = if ("start_ms" in row.columns || "end_ms" in row.columns) LocalHistoryStore.payload(db, row, true).orEmpty() else emptyMap()
                    val start = if ("start_ms" in before) before["start_ms"] as? Long ?: return null else c.getLong(0)
                    val end = if ("end_ms" in before) before["end_ms"] as? Long ?: return null else c.getLong(1)
                    if (end < start) return null
                }
            }
            id
        }.toSet()
        if (ids.isEmpty()) return null
        for (row in rows.filter { it.table != "sessions" }) {
            if (row.table != "session_tags" || row.operation !in setOf("INSERT", "DELETE")) return null
            val payload = LocalHistoryStore.payload(db, row, row.operation == "DELETE") ?: return null
            if (payload.keys != setOf("session_id", "tag_id") || payload["session_id"] !in ids || payload["session_id"] in running || payload["tag_id"] !is Long) return null
        }
        return ids
    }
}
