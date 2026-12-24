package com.example.multitimetracker.widget

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.multitimetracker.R
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.example.multitimetracker.persistence.SessionRepository
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import kotlin.random.Random

/** One widget tap creates one new session and, if needed, its tag. */
@OptIn(CapsuleWriteApi::class)
internal object QuickSessionRunner {
    sealed interface Result {
        data class Success(val sessionId: Long, val title: String) : Result
        data class Failure(val error: Exception) : Result
        data object Unavailable : Result
    }

    fun run(
        context: Context,
        appWidgetId: Int,
        sessionStarter: (String, Long, Set<Long>) -> Long = { title, at, tags ->
            SessionRepository(context).insertSession(title, at, endMs = null, tagIds = tags)
        },
        auditInsert: (String, Long, Long) -> Unit = { _, _, _ -> Unit },
        notifyChanged: (Context) -> Unit = ::notifySnapshotChanged,
        nowMs: Long = System.currentTimeMillis(),
    ): Result = try {
        // Keep the binding check and write on the same mounted profile.
        DatabaseGate.access {
            if (!QuickSessionWidgetPrefs.canRun(context, appWidgetId)) return@access Result.Unavailable
            val db = PersonalHubDatabase.get(context).openHelper.writableDatabase
            check(!db.inTransaction()) { "The widget must own the session commit" }
            val title = context.getString(R.string.quick_session_title_prefix, randomTitleSuffix()).trim()
            val repository = SessionRepository(context)
            fun confirmSession(id: Long, tagId: Long) {
                val saved = checkNotNull(repository.readSessionById(id))
                check(saved.title == title && saved.startMs == nowMs && saved.endMs == null && tagId in saved.tagIds)
            }
            val tagId: Long
            val sessionId: Long
            db.beginTransaction()
            try {
                tagId = SnapshotStore.ensureQuickSessionTag(db, nowMs)
                sessionId = sessionStarter(title, nowMs, setOf(tagId))
                check(sessionId > 0) { "Widget session was not inserted" }
                // Roll back the temporary tag too if a write silently failed.
                confirmSession(sessionId, tagId)
                SnapshotFieldRevisions.advanceGraphRevision(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            confirmSession(sessionId, tagId)
            // A reminder or feedback failure cannot undo a committed session.
            afterCommit("alarm reconciliation") { DefaultSessionCore(context).syncTimedSessionAlarm(sessionId) }
            afterCommit("audit feedback") { auditInsert(title, tagId, nowMs) }
            afterCommit("widget refresh") { notifyChanged(context) }
            Result.Success(sessionId, title)
        }
    } catch (error: Exception) {
        Result.Failure(error)
    }

    private fun randomTitleSuffix(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString { repeat(6) { append(alphabet[Random.nextInt(alphabet.length)]) } }
    }

    private fun notifySnapshotChanged(context: Context) {
        context.sendBroadcast(Intent(QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED).setPackage(context.packageName))
    }

    private inline fun afterCommit(operation: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            Log.w("QuickSessionWidget", "$operation failed after save: ${error.javaClass.simpleName}")
        }
    }
}
