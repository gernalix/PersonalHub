package com.gernalix.personalhub.notifications.capsules.archive

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubTimeFormat
import com.gernalix.personalhub.notifications.R

internal data class ReminderRow(val record: HubValueRecord, val module: String, val values: List<HubValue>)

/** A notification ID can be reused. Count each submitted emission once, never the clicks or callbacks. */
internal fun reminders(context: Context, start: Long = Long.MIN_VALUE, end: Long = Long.MAX_VALUE): List<ReminderRow> {
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    return db.query("""
        SELECT h.emission_id,h.module,coalesce(nullif(h.title,''),a.title),coalesce(nullif(h.message,''),a.message),
               h.occurred_at,h.entity_kind,h.entity_id,s.canonical_id,t.canonical_id,
               coalesce(nullif(h.channel,''),a.channel),coalesce(h.scheduled_at,a.scheduled_at),
               (SELECT group_concat(DISTINCT e.event) FROM notification_history e
                 WHERE e.emission_id=h.emission_id AND e.module=h.module)
        FROM notification_history h
        LEFT JOIN notification_history a ON a.emission_id=h.emission_id AND a.module=h.module AND a.event='POST_ATTEMPT'
        LEFT JOIN substances s ON h.entity_kind IN ('substances/substance','substances/planned-refill',
            'substances/planned-missed_dose','substances/planned-interaction_end') AND s.id=h.entity_id
        LEFT JOIN sessions t ON h.entity_kind='timer/session-local' AND t.id=h.entity_id
        WHERE h.event='POST_SUBMITTED' AND h.emission_id IS NOT NULL AND h.module IS NOT NULL
            AND h.occurred_at>=? AND h.occurred_at<?
        ORDER BY h.occurred_at DESC
    """.trimIndent(),arrayOf(start,end)).use { c ->
        val seen = hashSetOf<String>()
        buildList {
            while (c.moveToNext()) {
                val id = c.getString(0)
                val module = c.getString(1)
                if (id.isBlank() || !seen.add(id) || module.isBlank() || module == "wordpulse") continue
                val kind = c.getString(5).orEmpty()
                val raw = c.getString(6)?.takeIf(String::isNotBlank)
                val target = when {
                    raw == null || !kind.startsWith("$module/") -> null
                    !c.isNull(7) -> HubEntityRef("substances", "substance", c.getString(7))
                    !c.isNull(8) -> HubEntityRef("timer", "session", c.getString(8))
                    kind == "timer/session-local" || kind.startsWith("substances/planned-") -> null
                    else -> HubEntityRef(module, kind.substringAfter('/'), raw)
                }
                val title = c.getString(2)?.takeIf(String::isNotBlank) ?: context.getString(hubModuleTitle(module))
                val row = HubValueRecord(HubEntityRef("notifications", "reminder", id), title, c.getString(3),
                    c.getLong(4), destination = target)
                val channel = c.getString(9).orEmpty().trim()
                val scheduled = if (c.isNull(10)) null else c.getLong(10)
                val details = buildList {
                    if (!c.getString(2).isNullOrBlank()) add(HubValue("notification.title", title))
                    if (channel.isNotEmpty()) add(hubField("notification.channel", R.string.links_channel,
                        friendly(channel), channel, module))
                    if (kind.isNotBlank()) add(hubField("notification.entity", R.string.links_target_kind,
                        friendly(kind.substringAfter('/')), kind))
                    for (event in c.getString(11).orEmpty().split(',').filter(String::isNotBlank)) {
                        add(hubField("notification.event",R.string.links_event,friendly(event),event))
                    }
                    val actual = row.at
                    if (scheduled != null && scheduled > 0) {
                        add(hubField("notification.time", R.string.links_reminder_scheduled_time, HubTimeFormat.pattern(scheduled,"HH:mm")))
                        if (actual != null && actual > 0) {
                            if (actual >= scheduled) add(hubDuration(actual - scheduled, "notification.delay", R.string.links_delay))
                            else add(hubDuration(scheduled - actual, "notification.early", R.string.links_early))
                        }
                    }
                }
                add(ReminderRow(row, module, details))
            }
        }
    }
}

private fun friendly(name: String) = name.lowercase(java.util.Locale.ROOT).replace('_',' ').replace('-',' ')
    .replaceFirstChar(Char::uppercase)

private suspend fun HubValueBuilder.loadReminders(context: Context) {
    val rows = reminders(context)
    val supported = HubContextRuntime.adapters().map { it.moduleId to it.entityKind }.toSet()
    val targets = rows.mapNotNull { it.record.destination }.distinct()
    val labels = targets.filter { it.moduleId to it.entityKind in supported }.chunked(300)
        .flatMap { HubContextRuntime.summaries(it).values }.associate { it.ref to it.label }
    rows.forEach { (row, module, attributes) ->
        val target = row.destination
        val label = target?.let(labels::get)
        val fields = buildList {
            add(HubValue("module", context.getString(hubModuleTitle(module)),
                HubValueKey.Field("notification.module", "", module)))
            if (target != null) add(HubValue("destination", label ?: row.title, target))
            addAll(attributes)
        }
        record(row, fields)
    }
}

@Composable
internal fun RemindersDialog(close: () -> Unit) {
    HubInputDialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        HubValueHost(load = { loadReminders(it) }) {
            val index = LocalHubValues.current.index
            val rows = remember(index) { index.records("notifications", "reminder") }
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                    Row {
                        Text(stringResource(R.string.ph_reminders), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = close) { Text(stringResource(R.string.close)) }
                    }
                    if (index.incomplete) Text(stringResource(R.string.archive_error))
                    if (rows.isEmpty()) Text(stringResource(R.string.no_events))
                    LazyColumn {
                        items(rows, key = { it.ref.canonicalId }) { row ->
                            val destination = index.field(row.ref, "destination")
                            val module = index.field(row.ref, "module")
                            val title = index.field(row.ref, "notification.title")
                            val headline = title?.takeIf(index::repeated) ?: destination?.takeIf { it.label == row.title }
                            ListItem(
                                headlineContent = { HubValueText(row.title, headline, described = true) },
                                supportingContent = {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        HubValueLine(listOfNotNull(module, destination?.takeIf { it != headline }))
                                        row.at?.let { Text(HubTimeFormat.dateTime(it)) }
                                        HubRecordTags(row.ref)
                                        row.detail?.takeIf(String::isNotBlank)?.let { Text(it) }
                                        HubRelatedFields(row.ref)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
