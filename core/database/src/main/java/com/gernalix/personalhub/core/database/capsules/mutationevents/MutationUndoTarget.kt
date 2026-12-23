package com.gernalix.personalhub.core.database.capsules.mutationevents

import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.HubActivityStatus
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistory
import com.gernalix.personalhub.core.database.capsules.gitdata.GitHistoryStore
import com.gernalix.personalhub.core.database.capsules.history.LocalHistoryUndoEngine
import com.gernalix.personalhub.core.database.capsules.history.ArchivedHistoryStore

sealed interface MutationUndoTarget {
    data class Activity(val activityId: String) : MutationUndoTarget
    data class Git(val gitEventId: String) : MutationUndoTarget
    data class Local(val transactionId: String) : MutationUndoTarget
    data class Intakes(val transactionId: String) : MutationUndoTarget
    data class Timer(val transactionId: String) : MutationUndoTarget
}

internal val undoCompensationSources = setOf("hub_undo", "history_revert", "history_bulk_revert")

/** Never offer a low-level undo when it would reverse only part of a logical action. */
object MutationUndoResolver {
    fun resolve(db: SupportSQLiteDatabase, transactionId: String): MutationUndoTarget? {
        val events = MutationEventStore.byTransaction(db, transactionId)
        if (events.isEmpty() || events.any { it.actorType != "user" || it.actorSource in undoCompensationSources }) return null
        // These edits require domain-owned compensation.
        if (events.any {
                it.module == "timer" || it.eventType.startsWith("substances.intake.") ||
                    it.eventType.startsWith("wordpulse.word_session.")
            }) return null
        if (events.any { it.actorSource == "people_custom_field" }) {
            return if (events.all { it.module == "people" && it.actorSource == "people_custom_field" } &&
                LocalHistoryUndoEngine.available(db, transactionId)) MutationUndoTarget.Local(transactionId) else null
        }
        if (events.all { it.entityKind in setOf("hub/resource", "tags/tag") } && LocalHistoryUndoEngine.available(db, transactionId)) return MutationUndoTarget.Local(transactionId)
        val rows = GitHistoryStore.byGroup(db, transactionId)
        if (rows.isNotEmpty()) {
            if (rows.any { it.revertedBy != null || !ArchivedHistoryStore.contains(db, it.id) } ||
                GitHistory.domainRevertBlock(db, rows) != null) return null
            return MutationUndoTarget.Git(rows.first().id)
        }
        if (events.size != 1 || events.single().entityKind == "since_when/counter") return null
        return db.query(
            "SELECT id,reversible,status,reverted_at,reverts_activity_id FROM hub_activity_log WHERE group_id=?",
            arrayOf(transactionId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val id = cursor.getString(0)
            val safe = cursor.getInt(1) == 1 && cursor.getString(2) == HubActivityStatus.ACTIVE &&
                cursor.isNull(3) && cursor.isNull(4) && !cursor.moveToNext()
            if (safe) MutationUndoTarget.Activity(id) else null
        }
    }
}
