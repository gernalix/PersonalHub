package com.example.multitimetracker.persistence

import android.content.Context
import com.example.multitimetracker.TimeFenceTimerScheduler
import com.example.multitimetracker.capsules.alerts.core.hasDuplicateTimeFenceRuleForTriggerAndTags
import com.example.multitimetracker.capsules.alerts.core.replanRandomAlerts
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.util.CapsuleWriteApi
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.SnapshotFieldRevisions
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventDraft
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationEventStore
import org.json.JSONArray
import org.json.JSONObject

internal class DuplicateTimerAlertRestore : IllegalStateException()

/** Writes for the exact alerts selected in the trash. */
internal object TimerAlertTrash {
    private const val FIELD = "timeFenceRules"
    private const val EVENT = "timer.alert.trash_purged"
    private const val SOURCE = "timer_alert_trash"
    private class ChangedSelection : IllegalStateException()

    @OptIn(CapsuleWriteApi::class)
    fun restore(
        context: Context,
        version: SnapshotWriteVersion,
        selection: TimeFenceRule,
        visibleRules: List<TimeFenceRule>,
    ): CommittedSnapshotWrite<TimeFenceRule>? = try {
        SnapshotWriteFence.save(context, version) {
            val savedRules = SnapshotStore.load(context)?.timeFenceRules ?: throw ChangedSelection()
            val saved = savedRules.singleOrNull { it.id == selection.id && it.isDeleted } ?: throw ChangedSelection()
            if (saved != selection) throw ChangedSelection()
            if (hasDuplicateTimeFenceRuleForTriggerAndTags(savedRules, saved.id, saved.trigger, saved.tagIds) ||
                hasDuplicateTimeFenceRuleForTriggerAndTags(visibleRules, saved.id, saved.trigger, saved.tagIds)
            ) throw DuplicateTimerAlertRestore()

            val restored = saved.copy(isDeleted = false, deletedAtMs = null).replanRandomAlerts()
            val root = JSONObject(checkNotNull(SnapshotSqlite.readSnapshot(context)))
            val encoded = root.getJSONArray(FIELD)
            val rule = (0 until encoded.length()).asSequence().map(encoded::getJSONObject)
                .single { it.getLong("id") == restored.id }
            rule.put("isDeleted", false)
            rule.remove("deletedAtMs")
            rule.put("randomAlertsEnabled", restored.randomAlertsEnabled)
            rule.put("randomAlertsCount", restored.randomAlertsCount)
            rule.put("randomAlertsWindow", restored.randomAlertsWindow)
            rule.put("randomAlertIdentity", restored.randomAlertIdentity)
            rule.put("randomAlertScheduledAtMs", JSONArray(restored.randomAlertScheduledAtMs))
            SnapshotSqlite.writeSnapshot(context, root.toString())
            TimeFenceTimerScheduler.reconcileCommittedRandomAlerts(context, listOf(saved), listOf(restored))
            restored
        }
    } catch (_: ChangedSelection) {
        null
    }

    @OptIn(CapsuleWriteApi::class)
    fun purge(context: Context, version: SnapshotWriteVersion, selection: List<TimeFenceRule>): SnapshotWriteVersion? {
        val selected = selection.associateBy { it.id }
        require(selection.isNotEmpty() && selected.size == selection.size && selection.all { it.isDeleted })
        return try {
            SnapshotWriteFence.save(context, version) {
                val root = JSONObject(checkNotNull(SnapshotSqlite.readSnapshot(context)))
                val before = root.optJSONArray(FIELD) ?: throw ChangedSelection()
                val remaining = JSONArray()
                val removed = mutableSetOf<Long>()
                for (index in 0 until before.length()) {
                    val rule = before.getJSONObject(index)
                    val id = rule.getLong("id")
                    val target = selected[id]
                    if (target == null) {
                        remaining.put(rule)
                    } else {
                        val deletedAt = rule.optLong("deletedAtMs", -1L).takeIf { it > 0 }
                        if (!rule.optBoolean("isDeleted") || target.deletedAtMs != deletedAt || !removed.add(id)) {
                            throw ChangedSelection()
                        }
                    }
                }
                if (removed != selected.keys) throw ChangedSelection()

                root.put(FIELD, remaining)
                SnapshotSqlite.writeSnapshot(context, root.toString()) { db ->
                    val token = checkNotNull(SnapshotFieldRevisions.read(db, FIELD))
                    MutationEventStore.append(db, MutationEventDraft(
                        transactionId = MutationEventStore.newTransactionId(),
                        module = "timer",
                        entityType = "alert",
                        entityId = removed.singleOrNull()?.toString(),
                        eventType = EVENT,
                        actorSource = SOURCE,
                        beforeJson = JSONObject().put("rule_count", before.length()).toString(),
                        afterJson = JSONObject().put("rule_count", remaining.length()).toString(),
                        contextJson = JSONObject()
                            .put("removed_count", removed.size)
                            .put("field_epoch", token.epoch)
                            .put("field_revision", token.revision)
                            .toString(),
                    ))
                }
            }.version
        } catch (_: ChangedSelection) {
            null
        }
    }

    /** Authorize the empty array from this commit even after a crash before preferences are refreshed. */
    fun hasCommittedEmptyPurge(context: Context): Boolean {
        val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
        val token = SnapshotFieldRevisions.read(db, FIELD) ?: return false
        return db.query(
            """
            SELECT 1 FROM mutation_events
            WHERE module='timer' AND entity_type='alert' AND actor_type='user'
              AND actor_source=? AND event_type=? AND schema_version=1
              AND json_extract(before_json, '$.rule_count') > 0
              AND json_extract(after_json, '$.rule_count') = 0
              AND json_extract(context_json, '$.field_epoch') = ?
              AND json_extract(context_json, '$.field_revision') = CAST(? AS INTEGER)
            LIMIT 1
            """.trimIndent(),
            arrayOf(SOURCE, EVENT, token.epoch, token.revision.toString()),
        ).use { it.moveToFirst() }
    }
}
