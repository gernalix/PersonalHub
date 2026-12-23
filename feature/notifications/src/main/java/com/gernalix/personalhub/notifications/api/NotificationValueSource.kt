package com.gernalix.personalhub.notifications.api

import android.content.Context
import android.content.Intent
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.notifications.capsules.archive.*
import java.io.File
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

object NotificationValueSource : HubValueSource {
    override val changes = ArchiveStore.conversationChanges.drop(1).map { Unit }

    override fun dated(context: Context, profile: String, start: Long, end: Long, limit: Int): List<HubValueRecord> = buildList {
        for (reminder in reminders(context,start,end)) {
            add(reminder.record)
            if (size >= limit) return@buildList
        }
        if (!File(context.noBackupFilesDir, "notifications.sqlite").isFile) return@buildList
        // Event bodies stay in the archive. A tap opens the original detail in Notifications.
        val from = utc(java.time.Instant.ofEpochMilli(start).toString())
        val until = utc(java.time.Instant.ofEpochMilli(end).toString())
        ArchiveStore.get(context).read { db ->
            db.rawQuery("SELECT id,package,captured FROM events WHERE captured>=? AND captured<? ORDER BY captured DESC,id DESC LIMIT ?",
                arrayOf(from,until,(limit-size).toString())).use { c ->
                while(c.moveToNext()) add(HubValueRecord(HubEntityRef("notifications","event",c.getString(0)),
                    c.getString(1),at=java.time.Instant.parse(c.getString(2)).toEpochMilli()))
            }
        }
    }

    override fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
        if (targets.any { it.moduleId == "people" } && File(context.noBackupFilesDir, "notifications.sqlite").isFile) {
            ArchiveStore.get(context).linkedMessages(profile, targets, index)
        }
        if (targets.any { it.moduleId in setOf("timer","substances","places","soldi","shipments") }) {
            reminders(context).forEach { (row, _) ->
                row.destination?.takeIf(targets::contains)?.let { index.link(it, row) }
            }
        }
    }

    override fun intent(context: Context, profile: String, ref: HubEntityRef): Intent? {
        if (ref.moduleId != "notifications") return null
        val id = ref.canonicalId.toLongOrNull() ?: return null
        if (ref.entityKind == "event") return NotificationsRoute.eventIntent(context,id)
        if (ref.entityKind != "message") return null
        return ArchiveStore.get(context).sourceEvent(id)?.let { NotificationsRoute.eventIntent(context, it) }
    }
}
