package com.gernalix.personalhub.core.database.capsules.notificationhistory

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.UUID

/** Operational history of PH-owned notifications, not the device-wide Notifications archive. */
data class NotificationHistoryEvent(
    val profile: String,
    val emissionId: String?,
    val event: String,
    val occurredAt: Long,
    val notificationId: Int,
    val tag: String? = null,
    val channel: String? = null,
    val module: String? = null,
    val title: String? = null,
    val message: String? = null,
    val attemptedAt: Long? = null,
    val scheduledAt: Long? = null,
    val entityKind: String? = null,
    val entityId: String? = null,
    val detail: String? = null,
)

object NotificationHistoryStore {
    const val TABLE = "notification_history"

    /** Installed by the database owner, before the existing backup dirty triggers. */
    fun install(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS notification_history (
            event_id TEXT NOT NULL PRIMARY KEY, emission_id TEXT, event TEXT NOT NULL,
            occurred_at INTEGER NOT NULL, notification_id INTEGER NOT NULL, notification_tag TEXT,
            channel TEXT, module TEXT, title TEXT, message TEXT, attempted_at INTEGER,
            scheduled_at INTEGER, entity_kind TEXT, entity_id TEXT, detail TEXT
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS notification_history_time ON notification_history(occurred_at DESC,event_id DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS notification_history_emission ON notification_history(emission_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS notification_history_module_time ON notification_history(module,occurred_at DESC)")
    }

    internal fun append(db: SupportSQLiteDatabase, event: NotificationHistoryEvent) {
        db.execSQL("""INSERT INTO notification_history(event_id,emission_id,event,occurred_at,
            notification_id,notification_tag,channel,module,title,message,attempted_at,scheduled_at,
            entity_kind,entity_id,detail) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any?>(UUID.randomUUID().toString(),event.emissionId,event.event,event.occurredAt,
                event.notificationId,event.tag,event.channel,event.module,event.title,event.message,
                event.attemptedAt,event.scheduledAt,event.entityKind,event.entityId,event.detail))
    }
}

/**
 * Bounded, ordered writes on IO. Posting must not block Android's main thread, foreground-service
 * deadline, or a feature's profile lock. No polling, work scheduler, additional service or DB.
 * Only the mounted originating profile may receive a row. A crash/storage error can leave a gap.
 */
object NotificationHistoryJournal {
    private data class Entry(val app: Context, val event: NotificationHistoryEvent)
    private val queue = Channel<Entry>(512)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init {
        scope.launch {
            for ((app, event) in queue) {
                try {
                    DatabaseGate.access {
                        if (!DatabaseStartupGate.readyForOperationalHistory() ||
                            DatabaseProfiles.activeProfileId(app) != event.profile) {
                            Log.w("PHNotificationHistory", "History event omitted: database/profile unavailable")
                        } else {
                            NotificationHistoryStore.append(PersonalHubDatabase.get(app).openHelper.writableDatabase, event)
                        }
                    }
                } catch (error: Exception) {
                    // Never log notification content, entity IDs, tags or exception messages.
                    Log.w("PHNotificationHistory", "History write failed: " + error.javaClass.simpleName)
                }
            }
        }
    }

    fun record(context: Context, event: NotificationHistoryEvent) {
        if (!queue.trySend(Entry(context.applicationContext, event)).isSuccess)
            Log.w("PHNotificationHistory", "History queue full")
    }
}
