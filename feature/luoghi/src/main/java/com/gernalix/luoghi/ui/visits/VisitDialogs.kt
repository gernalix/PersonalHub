package com.gernalix.luoghi.ui.visits

import com.gernalix.luoghi.hub.visitRef
import com.gernalix.personalhub.core.hubcontext.*

import android.icu.text.ListFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.checkin.PlaceEventTypes
import com.gernalix.luoghi.capsules.visits.VisitAnomaly
import com.gernalix.luoghi.capsules.visits.VisitUiModel
import com.gernalix.luoghi.data.PlaceEventEntity
import com.gernalix.luoghi.ui.common.localizedDateTime
import com.gernalix.luoghi.ui.common.localizedDuration
import com.gernalix.luoghi.ui.common.rememberMinuteNow
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

@Composable
fun VisitDetailDialog(
    visit: VisitUiModel,
    events: List<PlaceEventEntity>,
    onEditEvent: (PlaceEventEntity) -> Unit,
    onDeleteEvent: (PlaceEventEntity) -> Unit,
    onDeleteVisit: (VisitUiModel) -> Unit,
    onDismiss: () -> Unit,
) {
    val name = visit.placeName.ifBlank { stringResource(R.string.place_unavailable) }
    val nowMs = rememberMinuteNow(visit.isActive)
    val displayedDurationMs = if (visit.isActive && visit.startedAt != null) {
        (nowMs - visit.startedAt).coerceAtLeast(0L)
    } else {
        visit.durationMs
    }
    val visibleAnomalies = if (visit.isActive) {
        visit.anomalies - VisitAnomaly.MISSING_CHECK_OUT
    } else {
        visit.anomalies
    }
    val relatedEvents = remember(visit.underlyingEventIds, events) {
        val ids = visit.underlyingEventIds.toSet()
        events.filter { it.id in ids }.sortedWith(compareBy<PlaceEventEntity> { it.timestamp }.thenBy { it.id })
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { HubValueText(name, LocalHubValues.current.index.field(visitRef(visit),"place")) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = visitDetailInterval(visit),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                val owner = visitRef(visit)
                val fields = LocalHubValues.current.index.fields(owner)
                HubValueText(stringResource(R.string.visit_duration_format, localizedDuration(displayedDurationMs)),
                    fields.firstOrNull { it.field == "visit.duration" }, style = MaterialTheme.typography.bodyMedium)
                HubValueLine(fields.filter { it.captionRes != 0 && it.field !in setOf("visit.duration", "visit.event") })
                HubRecordTags(owner)
                visit.address?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (visibleAnomalies.isNotEmpty()) {
                    Text(
                        text = anomalyList(visibleAnomalies),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        fontWeight = FontWeight.Medium,
                    )
                }
                HorizontalDivider()
                Text(
                    stringResource(R.string.underlying_events),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                relatedEvents.forEach { event ->
                    EventActionRow(
                        event = event,
                        onEdit = { onEditEvent(event) },
                        onDelete = { onDeleteEvent(event) },
                    )
                }
                if (relatedEvents.isEmpty()) {
                    Text(stringResource(R.string.underlying_events_unavailable))
                }
                if (visit.sessionUuid != null) {
                    TextButton(onClick = { onDeleteVisit(visit) }) {
                        Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text(
                            stringResource(R.string.history_delete_visit),
                            modifier = Modifier.padding(start = 8.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun EventActionRow(
    event: PlaceEventEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val label = if (event.eventType == PlaceEventTypes.CHECK_IN) {
        stringResource(R.string.history_check_in)
    } else {
        stringResource(R.string.history_check_out)
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            HubValueText(label, hubField("visit.event", R.string.links_event, label, event.eventType),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold))
            Text(localizedDateTime(event.timestamp), style = MaterialTheme.typography.bodyMedium)
            WorkflowyEntryButton(com.gernalix.personalhub.contracts.database.HubEntityRef("places", "visit", event.eventUuid))
            event.notes?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        IconButton(onClick = onEdit) {
            Icon(Icons.Outlined.Edit, contentDescription = stringResource(R.string.edit_event_format, label))
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Outlined.Delete,
                contentDescription = stringResource(R.string.delete_event_format, label),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
fun VisitEventEditDialog(
    event: PlaceEventEntity,
    onDismiss: () -> Unit,
    onSave: (Long, String?) -> Unit,
) {
    var timestampText by rememberSaveable(event.id) { mutableStateOf(formatVisitTimestampForInput(event.timestamp)) }
    var notesText by rememberSaveable(event.id) { mutableStateOf(event.notes.orEmpty()) }
    var parseFailed by rememberSaveable(event.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_edit_event_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = timestampText,
                    onValueChange = {
                        timestampText = it
                        parseFailed = false
                    },
                    label = { Text(stringResource(R.string.history_timestamp)) },
                    supportingText = {
                        Text(
                            if (parseFailed) stringResource(R.string.history_timestamp_invalid)
                            else stringResource(R.string.history_timestamp_hint)
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    isError = parseFailed,
                )
                OutlinedTextField(
                    value = notesText,
                    onValueChange = { notesText = it },
                    label = { Text(stringResource(R.string.notes)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val timestamp = parseVisitTimestampInput(timestampText, event.timestamp)
                if (timestamp == null) parseFailed = true else onSave(timestamp, notesText)
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
fun DeleteEventConfirmation(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_delete_event_title)) },
        text = { Text(stringResource(R.string.history_delete_event_confirm)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun DeleteVisitConfirmation(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_delete_visit_title)) },
        text = { Text(stringResource(R.string.history_delete_visit_confirm)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun visitDetailInterval(visit: VisitUiModel): String = when {
    visit.startedAt != null && visit.endedAt != null -> stringResource(
        R.string.visit_detail_interval_format,
        localizedDateTime(visit.startedAt),
        localizedDateTime(visit.endedAt),
    )
    visit.startedAt != null -> stringResource(
        R.string.visit_detail_active_format,
        localizedDateTime(visit.startedAt),
    )
    visit.endedAt != null -> stringResource(
        R.string.visit_detail_orphan_format,
        localizedDateTime(visit.endedAt),
    )
    else -> stringResource(R.string.visit_time_unavailable)
}

@Composable
private fun anomalyList(anomalies: Set<VisitAnomaly>): String {
    val labels = anomalies.map { anomaly ->
        stringResource(
            when (anomaly) {
                VisitAnomaly.MISSING_CHECK_IN -> R.string.history_anomaly_missing_check_in
                VisitAnomaly.MISSING_CHECK_OUT -> R.string.history_anomaly_open
                VisitAnomaly.MULTIPLE_CHECK_INS -> R.string.history_anomaly_multiple_check_ins
                VisitAnomaly.MULTIPLE_CHECK_OUTS -> R.string.history_anomaly_multiple_check_outs
                VisitAnomaly.NON_POSITIVE_DURATION -> R.string.history_anomaly_negative_duration
                VisitAnomaly.OVERLAP -> R.string.history_anomaly_overlap
                VisitAnomaly.MULTIPLE_OPEN_VISITS -> R.string.history_anomaly_multiple_open
                VisitAnomaly.PLACE_MISMATCH -> R.string.history_anomaly_place_mismatch
                VisitAnomaly.UNUSUAL_DURATION -> R.string.history_anomaly_unusual_duration
                VisitAnomaly.UNKNOWN_EVENT_TYPE -> R.string.history_anomaly_unknown_event
            }
        )
    }
    val locale = Locale.ENGLISH
    return remember(labels, locale) { ListFormatter.getInstance(locale).format(labels) }
}

fun formatVisitTimestampForInput(timestamp: Long): String =
    HISTORY_EDIT_FORMATTER.format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()))

fun parseVisitTimestampInput(value: String, unchangedTimestamp: Long? = null): Long? {
    val text = value.trim()
    // Editing only notes must preserve milliseconds and the chosen DST offset.
    if (unchangedTimestamp != null && text == formatVisitTimestampForInput(unchangedTimestamp)) return unchangedTimestamp
    for (formatter in HISTORY_INPUT_FORMATTERS) {
        val local = try { LocalDateTime.parse(text, formatter) } catch (_: DateTimeParseException) { continue }
        val zone = ZoneId.systemDefault()
        if (zone.rules.getValidOffsets(local).isEmpty()) return null
        return local.atZone(zone).toInstant().toEpochMilli()
    }
    return null
}

private val HISTORY_EDIT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("d/M/uuuu HH:mm:ss", java.util.Locale.ROOT)
private val HISTORY_INPUT_FORMATTERS = listOf("d/M/uuuu HH:mm", "d/M/uu HH:mm").map { pattern ->
    java.time.format.DateTimeFormatterBuilder().appendPattern(pattern)
        .optionalStart().appendPattern(":ss").optionalEnd()
        .toFormatter(java.util.Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT)
}
