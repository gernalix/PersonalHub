package com.gernalix.luoghi.hub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.R
import com.gernalix.personalhub.core.database.DatabaseProfiles
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.text.DateFormat

private val inputTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
private val tabs = listOf("coverage", "transition", "notification", "visit")

@Composable
fun GeofenceDiagnosticsScreen() {
    if (BuildConfig.PLAY_DISTRIBUTION) return
    val context = LocalContext.current.applicationContext
    val profile = remember { DatabaseProfiles.activeProfileId(context) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf(LocalDateTime.now().minusHours(24).format(inputTime)) }
    var to by rememberSaveable { mutableStateOf("") }
    var appliedQuery by rememberSaveable { mutableStateOf("") }
    var fromMs by rememberSaveable { mutableLongStateOf(System.currentTimeMillis() - 86_400_000L) }
    var toMs by rememberSaveable { mutableLongStateOf(Long.MAX_VALUE) }
    var revision by rememberSaveable { mutableIntStateOf(0) }
    var cursor by rememberSaveable { mutableStateOf<String?>(null) }
    var page by remember(profile, tab, fromMs, toMs, appliedQuery, cursor, revision) {
        mutableStateOf<JSONObject?>(null)
    }
    var error by remember { mutableStateOf(false) }
    var invalidRange by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    fun resetPage() { cursor = null; revision++ }
    fun applyRange() {
        val range = runCatching {
            val zone = ZoneId.systemDefault()
            val start = if (from.isBlank()) 0L else LocalDateTime.parse(from, inputTime).atZone(zone).toInstant().toEpochMilli()
            val end = if (to.isBlank()) Long.MAX_VALUE else LocalDateTime.parse(to, inputTime).atZone(zone).toInstant().toEpochMilli()
            require(start >= 0L && start <= end)
            start to end
        }.getOrNull()
        invalidRange = range == null
        if (range != null) {
            fromMs = range.first
            toMs = range.second
            appliedQuery = query.trim()
            resetPage()
        }
    }

    LaunchedEffect(profile, tab, fromMs, toMs, appliedQuery, cursor, revision) {
        loading = true
        error = false
        page = null
        try {
            page = GeofenceDiagnosticsAccess.read(context, profile, tabs[tab], fromMs, toMs,
                appliedQuery.ifBlank { null }, cursor, 10)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
        finally { loading = false }
    }
    Text(stringResource(if (tabs[tab] == "visit") R.string.geofence_diag_visits_help else R.string.geofence_diag_help),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(R.string.geofence_diag_coverage, R.string.geofence_diag_transitions, R.string.geofence_diag_notifications,
            R.string.geofence_diag_visits)
            .forEachIndexed { index, label ->
                FilterChip(selected = index == tab, onClick = { tab = index; resetPage() }, label = { Text(stringResource(label)) })
            }
    }
    OutlinedTextField(query, { query = it.take(200) }, label = { Text(stringResource(R.string.geofence_diag_search)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(from, { from = it.take(16) }, label = { Text(stringResource(R.string.geofence_diag_from)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalidRange)
    OutlinedTextField(to, { to = it.take(16) }, label = { Text(stringResource(R.string.geofence_diag_to)) },
        modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalidRange)
    Text(stringResource(R.string.geofence_diag_date_format), style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = ::applyRange) { Text(stringResource(R.string.geofence_diag_apply)) }
        OutlinedButton(onClick = {
            from = ""; to = ""; applyRange()
        }) { Text(stringResource(R.string.geofence_diag_all)) }
    }
    if (invalidRange) Text(stringResource(R.string.geofence_diag_invalid), color = MaterialTheme.colorScheme.error)
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error) {
        Text(stringResource(R.string.geofence_diag_error), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { revision++ }) { Text(stringResource(R.string.geofence_diag_refresh)) }
    }
    page?.let { result ->
        if (result.optBoolean("write_error_in_process") || result.optInt("damaged_records") > 0) {
            Text(stringResource(R.string.geofence_diag_incomplete), color = MaterialTheme.colorScheme.error)
        }
        val baseline = result.optJSONObject("coverage_before_range")
        if (tab == 0 && cursor == null && baseline != null) {
            Text(stringResource(R.string.geofence_diag_baseline), style = MaterialTheme.typography.titleSmall)
            CoverageRecord(baseline)
        }
        if (result.has("missed_check_ins")) {
            Text(stringResource(R.string.geofence_diag_visit_totals, result.getInt("missed_check_ins"),
                result.getInt("automatic_check_ins"), result.getInt("manual_check_outs"), result.getInt("automatic_check_outs")),
                style = MaterialTheme.typography.titleSmall)
        }
        val rows = result.optJSONArray("rows")
        if (rows == null || rows.length() == 0) Text(stringResource(R.string.geofence_diag_empty))
        else for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            key(row.optString("sequence")) {
                when (tab) {
                    0 -> CoverageRecord(row)
                    1 -> TransitionRecord(row)
                    2 -> NotificationRecord(row)
                    3 -> VisitRecord(row)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (cursor != null) TextButton(onClick = ::resetPage) { Text(stringResource(R.string.geofence_diag_newest)) }
            if (!result.isNull("next_before")) Button(onClick = { cursor = result.getString("next_before") }) {
                Text(stringResource(R.string.geofence_diag_older))
            }
        }
    }
}

private fun JSONObject.time(key: String): String =
    if (!has(key) || isNull(key)) "—" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(getLong(key)))
private fun JSONObject.field(key: String) = if (!has(key) || isNull(key)) "—" else get(key).toString()
private fun JSONObject.name() = optString("place_name").takeIf { it.isNotBlank() && it != "null" } ?: field("place_uuid")
private fun human(code: String) = code.replace('_', ' ').lowercase(java.util.Locale.ROOT).replaceFirstChar { it.uppercase() }

@Composable
private fun RecordCard(content: @Composable () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) { content() }
    }
}

@Composable
private fun CoverageRecord(row: JSONObject) {
    var expanded by remember(row.optString("sequence")) { mutableStateOf(false) }
    var excluded by remember(row.optString("sequence")) { mutableStateOf(false) }
    val selected = row.optJSONArray("selected")
    RecordCard {
        Text(row.time("recorded_at_ms"), style = MaterialTheme.typography.labelMedium)
        Text(human(row.optString("state")), style = MaterialTheme.typography.titleMedium)
        Text(human(row.optString("reason")))
        Text(stringResource(if (row.optBoolean("acknowledged")) R.string.geofence_diag_ack else R.string.geofence_diag_unknown))
        if (row.has("slot_count")) Text(stringResource(R.string.geofence_diag_slots, row.field("slot_count"), row.field("eligible")))
        if (!row.isNull("error_code")) Text(stringResource(R.string.geofence_diag_code, row.field("error_code")))
        row.optJSONObject("technical_fence")?.let {
            Text(stringResource(R.string.geofence_diag_macro, it.field("latitude"), it.field("longitude"), it.field("radius_m"), it.field("anchor_accuracy_m")))
        }
        if (selected != null && selected.length() > 0) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(stringResource(R.string.geofence_diag_selected, selected.length()))
            }
            if (expanded) for (i in 0 until selected.length()) {
                val place = selected.getJSONObject(i)
                Text("${place.name()} · ${place.field("radius_m")} m · ${human(place.optString("reason"))}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        val omitted = row.optJSONArray("excluded")
        if (omitted != null && omitted.length() > 0) {
            TextButton(onClick = { excluded = !excluded }) {
                Text(stringResource(R.string.geofence_diag_excluded, row.optInt("excluded_count")))
            }
            if (excluded) for (i in 0 until omitted.length()) {
                val place = omitted.getJSONObject(i)
                Text("${place.name()} · ${human(place.optString("reason"))}", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (row.optInt("excluded_truncated") > 0) Text(stringResource(R.string.geofence_diag_truncated, row.getInt("excluded_truncated")))
    }
}

@Composable
private fun VisitRecord(row: JSONObject) = RecordCard {
    Text(row.name(), style = MaterialTheme.typography.titleMedium)
    Text(row.time("event_at_ms"), style = MaterialTheme.typography.labelMedium)
    val type = stringResource(if (row.getString("event_type") == "CHECK_IN")
        R.string.geofence_diag_in else R.string.geofence_diag_out)
    Text(stringResource(R.string.geofence_diag_origin, type, human(row.getString("origin"))))
    if (row.getBoolean("missed_check_in"))
        Text(stringResource(R.string.geofence_diag_missed), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun TransitionRecord(row: JSONObject) = RecordCard {
    Text(row.name(), style = MaterialTheme.typography.titleMedium)
    Text("${row.field("transition")} · ${human(row.field("outcome"))}")
    Text(stringResource(R.string.geofence_diag_detected, row.time("detected_at_ms")))
    Text(stringResource(R.string.geofence_diag_received, row.time("received_at_ms")))
    if (!row.isNull("processed_at_ms")) Text(stringResource(R.string.geofence_diag_processed, row.time("processed_at_ms")))
    Text(stringResource(R.string.geofence_diag_accuracy, row.field("accuracy_m"), row.field("distance_m")))
    Text(human(row.field("source")), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun NotificationRecord(row: JSONObject) = RecordCard {
    Text(row.name(), style = MaterialTheme.typography.titleMedium)
    Text("${human(row.field("prompt_type"))} · ${human(row.field("status"))}")
    Text(stringResource(R.string.geofence_diag_detected, row.time("detected_at_ms")))
    Text(stringResource(R.string.geofence_diag_posted, row.time("posted_at_ms")))
    if (!row.isNull("notification_latency_ms")) Text(stringResource(R.string.geofence_diag_latency, row.getLong("notification_latency_ms") / 1000.0))
    if (!row.isNull("resolved_at_ms")) Text(stringResource(R.string.geofence_diag_resolved, row.time("resolved_at_ms")))
    val events = row.optJSONArray("events")
    if (events != null) for (i in 0 until events.length()) {
        val event = events.getJSONObject(i)
        val detail = when (event.optString("event")) {
            "RESPONSE" -> "${event.field("answer")} · ${human(event.field("outcome"))}"
            "CANCELLED" -> human(event.field("reason"))
            else -> human(event.field("event"))
        }
        Text("${event.time("event_at_ms")} · $detail", style = MaterialTheme.typography.bodySmall)
    }
}
