package com.gernalix.personalhub.sincewhen

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.R
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

internal data class SinceWhenEditBaseline(val counter: SinceWhenCounterEntity, val tagIds: Set<String>)

internal class SinceWhenCounterChanged : IllegalStateException()

internal suspend fun saveSinceWhenCounter(
    db: PersonalHubDatabase,
    value: SinceWhenCounterEntity,
    tagIds: Set<String>,
    baseline: SinceWhenEditBaseline?,
): Long = withContext(Dispatchers.IO) {
    val original = baseline?.counter
    require(value.id == (original?.id ?: 0L) && (original == null || original.mode == value.mode))
    val draft = value.copy(
        title = if (value.title == original?.title) value.title else value.title.trim(),
        description = if (value.description == original?.description) value.description else value.description.trim(),
    )
    require(draft.title.isNotBlank())
    require(draft.mode in CounterModes.all)
    require(draft.hasValidInterval())
    require(counterDisplayUnits(draft.displayUnitsJson).isNotEmpty())

    db.withTransaction {
        val dao = db.sinceWhenCounterDao()
        val id = if (original == null) {
            dao.insert(draft)
        } else {
            val current = dao.get(original.id) ?: throw SinceWhenCounterChanged()
            if (current.canonicalId != original.canonicalId || current.mode != original.mode) {
                throw SinceWhenCounterChanged()
            }
            val updated = mergeCounterEdit(original, draft, current)
            if (!updated.hasValidInterval()) throw SinceWhenCounterChanged()
            if (updated != current) dao.update(updated)
            current.id
        }
        val originalTags = baseline?.tagIds.orEmpty()
        val removed = originalTags - tagIds
        val added = tagIds - originalTags
        if (removed.isNotEmpty() || added.isNotEmpty()) {
            val canonicalId = original?.canonicalId ?: requireNotNull(dao.get(id)).canonicalId
            val target = HubEntityRef("since_when", "counter", canonicalId)
            val tags = SharedTagEngine(db)
            if (removed.isNotEmpty()) tags.remove(target, removed)
            tags.assign(target, added)
        }
        id
    }
}

private fun mergeCounterEdit(
    original: SinceWhenCounterEntity,
    draft: SinceWhenCounterEntity,
    current: SinceWhenCounterEntity,
): SinceWhenCounterEntity {
    fun <T> merge(opened: T, edited: T, stored: T): T = when {
        edited == opened -> stored
        stored == opened || stored == edited -> edited
        else -> throw SinceWhenCounterChanged()
    }
    val originalUnits = original.displayUnitsJson
    val draftUnits = draft.displayUnitsJson
    val currentUnits = current.displayUnitsJson
    val mergedUnits = if (draftUnits == originalUnits) {
        currentUnits
    } else {
        val opened = counterDisplayUnits(originalUnits)
        val edited = counterDisplayUnits(draftUnits)
        val stored = counterDisplayUnits(currentUnits)
        if (merge(opened, edited, stored) == stored) currentUnits else draftUnits
    }
    return current.copy(
        title = merge(original.title, draft.title, current.title),
        description = merge(original.description, draft.description, current.description),
        initialTimestamp = merge(original.initialTimestamp, draft.initialTimestamp, current.initialTimestamp),
        endTimestamp = merge(original.endTimestamp, draft.endTimestamp, current.endTimestamp),
        colorArgb = merge(original.colorArgb, draft.colorArgb, current.colorArgb),
        displayUnitsJson = mergedUnits,
    )
}

private fun counterDisplayUnits(json: String): Set<String> {
    val array = JSONArray(json)
    return (0 until array.length()).map { array.getString(it) }.toSet()
}

private fun SinceWhenCounterEntity.hasValidInterval(): Boolean =
    endTimestamp?.let { it > initialTimestamp } ?: true

/** Material date values are UTC calendar days; stored values are instants shown in the local zone. */
internal fun sinceWhenPickedTimestamp(original: Long, dateMillis: Long, hour: Int, minute: Int, zone: ZoneId): Long {
    val previous = Instant.ofEpochMilli(original).atZone(zone)
    val date = Instant.ofEpochMilli(dateMillis).atZone(ZoneOffset.UTC).toLocalDate()
    val local = date.atTime(hour, minute, previous.second, previous.nano)
    return ZonedDateTime.ofLocal(local, zone, previous.offset).toInstant().toEpochMilli()
}

internal fun formatSinceWhenTimestamp(timestamp: Long): String = DateTimeFormatter
    .ofPattern("d MMM uuuu HH:mm:ss", Locale.ENGLISH)
    .format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()))

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SinceWhenEditorDialog(initial: SinceWhenCounterEntity?, onDismiss: () -> Unit, onSaved: () -> Unit, mode: String = CounterModes.SINCE_WHEN) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val db = remember { PersonalHubDatabase.get(context) }
    val tags = remember(db) { SharedTagEngine(db) }
    val namespace = CounterModes.namespace(mode)
    val available by tags.observe(namespace).collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var value by remember(initial) { mutableStateOf(initial ?: SinceWhenCounterEntity(title = "", initialTimestamp = if (mode == CounterModes.COUNTDOWN) ZonedDateTime.now().plusDays(1).toInstant().toEpochMilli() else System.currentTimeMillis(), createdAt = System.currentTimeMillis(), mode = mode, displayUnitsJson = if (mode == CounterModes.COUNTDOWN) "[\"DAYS\",\"HOURS\",\"MINUTES\",\"SECONDS\"]" else "[\"DAYS\"]")) }
    var hasEnd by remember(initial) { mutableStateOf(initial?.endTimestamp != null) }
    var end by remember(initial) { mutableLongStateOf(initial?.endTimestamp ?: System.currentTimeMillis()) }
    var selectedTags by remember(initial) { mutableStateOf(emptySet<String>()) }
    var originalTagIds by remember(initial) { mutableStateOf<Set<String>?>(if (initial == null) emptySet() else null) }
    var tagLoadFailed by remember(initial) { mutableStateOf(false) }
    var tagLoadAttempt by remember(initial) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<Int?>(null) }
    var pickEnd by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(initial, namespace, tagLoadAttempt) {
        if (initial == null) return@LaunchedEffect
        try {
            val ids = withContext(Dispatchers.IO) {
                tags.tags(HubEntityRef("since_when", "counter", initial.canonicalId))
                    .filter { it.namespace == namespace || it.isGlobal }
                    .map { it.id }.toSet()
            }
            originalTagIds = ids
            selectedTags = ids
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            tagLoadFailed = true
        }
    }
    val tagsReady = originalTagIds != null
    val units = remember(value.displayUnitsJson) { counterDisplayUnits(value.displayUnitsJson) }
    val valid = value.title.isNotBlank() && units.isNotEmpty() && (!hasEnd || end > value.initialTimestamp)
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(stringResource(if (initial == null) R.string.since_when_editor_create else R.string.since_when_editor_edit))
                saveError?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("sincewhen-save"),
                enabled = valid && tagsReady && !saving,
                onClick = save@{
                    if (saving || !valid) return@save
                    val openedTags = originalTagIds ?: return@save
                    val baseline = initial?.let { SinceWhenEditBaseline(it, openedTags) }
                    val draft = value.copy(endTimestamp = if (hasEnd) end else null)
                    val draftTags = selectedTags
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            saveSinceWhenCounter(db, draft, draftTags, baseline)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: SinceWhenCounterChanged) {
                            saveError = R.string.since_when_editor_save_conflict
                        } catch (_: Exception) {
                            saveError = R.string.since_when_editor_save_error
                        } finally {
                            saving = false
                        }
                        if (saveError == null) onSaved()
                    }
                },
            ) { Text(stringResource(R.string.since_when_editor_save)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.since_when_editor_cancel)) } },
        text = {
            Column(Modifier.testTag("sincewhen-fields").verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value.title, { value = value.copy(title = it) }, modifier = Modifier.fillMaxWidth().testTag("sincewhen-title"), label = { Text(stringResource(R.string.since_when_editor_counter_name)) }, singleLine = true, enabled = !saving)
                OutlinedTextField(value.description, { value = value.copy(description = it) }, modifier = Modifier.fillMaxWidth().testTag("sincewhen-description"), label = { Text(stringResource(R.string.since_when_editor_description)) }, enabled = !saving)
                TextButton(modifier = Modifier.testTag("sincewhen-start"), enabled = !saving, onClick = { pickEnd = false }) {
                    Text(stringResource(if (mode == CounterModes.COUNTDOWN) R.string.countdown_target else R.string.since_when_editor_starts_from, formatSinceWhenTimestamp(value.initialTimestamp)))
                }
                Row { Checkbox(hasEnd, { hasEnd = it }, modifier = Modifier.testTag("sincewhen-has-end"), enabled = !saving); Text(stringResource(R.string.since_when_editor_has_end)) }
                if (hasEnd) {
                    TextButton(modifier = Modifier.testTag("sincewhen-end"), enabled = !saving, onClick = { pickEnd = true }) { Text(stringResource(R.string.since_when_editor_ends_at, formatSinceWhenTimestamp(end))) }
                    if (end <= value.initialTimestamp) Text(stringResource(R.string.since_when_editor_end_error), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.since_when_editor_color))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0xFF168A83L to R.string.since_when_editor_teal, 0xFF2B5DAAL to R.string.since_when_editor_blue, 0xFFB86E00L to R.string.since_when_editor_amber, 0xFF9B3D5CL to R.string.since_when_editor_rose, 0xFF5E7F28L to R.string.since_when_editor_olive, 0xFF5C6470L to R.string.since_when_editor_slate).forEach { (color, label) ->
                        FilterChip(value.colorArgb == color, { value = value.copy(colorArgb = color) }, label = { Text(stringResource(label)) }, enabled = !saving, modifier = Modifier.testTag("sincewhen-color-$color"), leadingIcon = { Surface(color = androidx.compose.ui.graphics.Color(color)) { Spacer(Modifier.size(14.dp)) } })
                    }
                }
                Text(stringResource(R.string.since_when_editor_units))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("YEARS" to R.string.since_when_editor_years, "MONTHS" to R.string.since_when_editor_months, "WEEKS" to R.string.since_when_editor_weeks, "DAYS" to R.string.since_when_editor_days, "HOURS" to R.string.since_when_editor_hours, "MINUTES" to R.string.since_when_editor_minutes, "SECONDS" to R.string.since_when_editor_seconds).forEach { (unit, label) ->
                        FilterChip(unit in units, { val next = if (unit in units) units - unit else units + unit; value = value.copy(displayUnitsJson = JSONArray(next.toList()).toString()) }, label = { Text(stringResource(label)) }, enabled = !saving, modifier = Modifier.testTag("sincewhen-unit-$unit"))
                    }
                }
                Text(stringResource(if (mode == CounterModes.COUNTDOWN) R.string.countdown_tags else R.string.since_when_editor_tags))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    available.filter { !it.archived || it.id in selectedTags }.forEach { tag ->
                        FilterChip(tag.id in selectedTags, { selectedTags = if (tag.id in selectedTags) selectedTags - tag.id else selectedTags + tag.id }, label = { Text(tag.name) }, enabled = tagsReady && !saving, modifier = Modifier.testTag("sincewhen-tag-${tag.id}"))
                    }
                }
                if (available.isEmpty()) Text(stringResource(if (mode == CounterModes.COUNTDOWN) R.string.countdown_no_tags else R.string.since_when_editor_no_tags))
                if (tagLoadFailed) {
                    Text(stringResource(R.string.since_when_editor_tag_load_error), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { tagLoadFailed = false; tagLoadAttempt++ }) {
                        Text(stringResource(R.string.since_when_editor_retry))
                    }
                }
            }
        },
    )
    pickEnd?.let { isEnd ->
        SinceWhenDateTimePicker(if (isEnd) end else value.initialTimestamp, onDismiss = { pickEnd = null }) { picked ->
            if (isEnd) end = picked else value = value.copy(initialTimestamp = picked)
            pickEnd = null
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SinceWhenDateTimePicker(initial: Long, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val zone = remember { ZoneId.systemDefault() }
    val local = remember(initial) { Instant.ofEpochMilli(initial).atZone(zone) }
    val date = rememberDatePickerState(initialSelectedDateMillis = local.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    var hour by remember { mutableStateOf(local.hour.toString()) }
    var minute by remember { mutableStateOf(local.minute.toString()) }
    val h = hour.toIntOrNull()
    val m = minute.toIntOrNull()
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = { TextButton(modifier = Modifier.testTag("sincewhen-time-confirm"), enabled = h in 0..23 && m in 0..59 && date.selectedDateMillis != null, onClick = { onConfirm(sinceWhenPickedTimestamp(initial, date.selectedDateMillis!!, h!!, m!!, zone)) }) { Text(stringResource(R.string.since_when_editor_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.since_when_editor_cancel)) } },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            com.gernalix.personalhub.core.ui.HubDatePicker(date)
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(hour, { hour = it.filter(Char::isDigit).take(2) }, modifier = Modifier.weight(1f).testTag("sincewhen-hour"), label = { Text(stringResource(R.string.since_when_editor_hours)) }, singleLine = true, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                OutlinedTextField(minute, { minute = it.filter(Char::isDigit).take(2) }, modifier = Modifier.weight(1f).testTag("sincewhen-minute"), label = { Text(stringResource(R.string.since_when_editor_minutes)) }, singleLine = true, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            }
        }
    }
}
