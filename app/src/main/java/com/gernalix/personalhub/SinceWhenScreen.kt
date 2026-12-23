package com.gernalix.personalhub

import androidx.compose.runtime.mutableLongStateOf
import androidx.core.net.toUri
import android.content.Intent
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubOpenTarget
import com.gernalix.personalhub.contracts.database.SinceWhenCounterEntity
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.sincewhen.CounterElapsed
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.ui.HubFeedback
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SinceWhenScreen(onBack: () -> Unit, initialCounterId: Long? = null, mode: String = CounterModes.SINCE_WHEN) {
    val context = LocalContext.current
    val database = remember(context) { PersonalHubDatabase.get(context) }
    val dao = remember(database) { database.sinceWhenCounterDao() }
    val allCounters by remember(dao) { dao.observeAll() }.collectAsState(initial = emptyList())
    val counters = remember(allCounters, mode) { allCounters.filter { it.mode == mode } }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(mode, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { now = System.currentTimeMillis(); delay(1_000) }
        }
    }
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<SinceWhenCounterEntity?>(null) }
    var initialEditorOpened by remember(initialCounterId) { mutableStateOf(false) }
    var linkedCounterId by remember { mutableStateOf<String?>(null) }
    var deletingCounters by remember(database) { mutableStateOf(emptySet<String>()) }
    val changedMessage = stringResource(R.string.since_when_delete_changed)
    val deleteFailedMessage = stringResource(R.string.since_when_delete_failed)
    var showCreate by remember { mutableStateOf(false) }
    val sourceRefsByCounter = remember(counters) {
        counters.mapNotNull { counter -> counter.sourceRef()?.let { counter.id to it } }.toMap()
    }
    val sourceRefs = remember(sourceRefsByCounter) { sourceRefsByCounter.values.toSet() }
    val sourceLinks = remember(mode) { mutableStateMapOf<HubEntityRef, Pair<String, HubOpenTarget>>() }
    LaunchedEffect(initialCounterId, counters) {
        val initial = initialCounterId?.let { id -> counters.firstOrNull { it.id == id } }
        if (initial != null && !initialEditorOpened) {
            initialEditorOpened = true
            editing = initial
            showCreate = true
        }
    }
    LaunchedEffect(mode, sourceRefs, lifecycle) {
        sourceLinks.keys.retainAll(sourceRefs)
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            coroutineScope {
                for (group in sourceRefs.groupBy { it.moduleId to it.entityKind }.values) {
                    launch {
                        val resolved = loadCounterSourceLinks(group)
                        ensureActive()
                        for (ref in group) if (ref !in resolved) sourceLinks.remove(ref)
                        sourceLinks.putAll(resolved)
                    }
                }
            }
        }
    }
    val rows = allCounters
    HubValueHost(revision = rows, load = {
        rows.forEach { row ->
            val owner = HubEntityRef("since_when", "counter", row.canonicalId)
            val record = HubValueRecord(owner, row.title, at = row.initialTimestamp, groupModule = CounterModes.module(row.mode))
            record(record, counterValues(row, it), localId = row.id.toString())
            row.sourceRef()?.let { link(it, record) }
        }
    }) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(if (mode == CounterModes.COUNTDOWN) com.gernalix.personalhub.core.ui.R.string.countdown_title else R.string.since_when_title)) },
                    navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.since_when_back)) } },
                    actions = { TextButton(modifier = Modifier.testTag("sincewhen-history"), onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW,
                            com.gernalix.personalhub.contracts.database.HubDeepLinkContract.moduleHistoryUri(CounterModes.module(mode))).setPackage(context.packageName))
                    }) { Text(stringResource(R.string.activity_title)) } },
                )
            },
            floatingActionButton = {
                FloatingActionButton(modifier = Modifier.testTag("sincewhen-create"), onClick = { editing = null; showCreate = true }) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.since_when_create))
                }
            },
        ) { padding ->
            if (counters.isEmpty()) {
                Text(stringResource(if (mode == CounterModes.COUNTDOWN) com.gernalix.personalhub.core.ui.R.string.countdown_empty else R.string.since_when_empty), modifier = Modifier.padding(padding).padding(20.dp))
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(counters, key = SinceWhenCounterEntity::canonicalId) { counter ->
                        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row {
                                    Column(Modifier.weight(1f)) {
                                        val owner = HubEntityRef("since_when", "counter", counter.canonicalId)
                                        HubValueText(counter.title, LocalHubValues.current.index.field(owner, "counter.title"),
                                            style = MaterialTheme.typography.titleMedium, described = true)
                                        Text(formatSinceWhenDate(counter.initialTimestamp), style = MaterialTheme.typography.bodyMedium)
                                        Text(counterDurationText(counter, now), style = MaterialTheme.typography.headlineSmall,
                                            color = androidx.compose.ui.graphics.Color(counter.colorArgb))
                                    }
                                    IconButton(modifier = Modifier.testTag("sincewhen-edit-${counter.id}"), onClick = { editing = counter; showCreate = true }) {
                                        Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.since_when_edit_action))
                                    }
                                    IconButton(
                                        enabled = counter.canonicalId !in deletingCounters,
                                        onClick = delete@{
                                            val id = counter.canonicalId
                                            if (id in deletingCounters) return@delete
                                            deletingCounters = deletingCounters + id
                                            scope.launch {
                                                try {
                                                    if (!deleteSinceWhenCounter(database, counter)) HubFeedback.post(changedMessage)
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (_: Exception) {
                                                    HubFeedback.post(deleteFailedMessage)
                                                } finally {
                                                    deletingCounters = deletingCounters - id
                                                }
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.since_when_delete))
                                    }
                                }
                                val owner = HubEntityRef("since_when", "counter", counter.canonicalId)
                                HubRecordTags(owner)
                                HubRelatedFields(owner)
                                counter.description.takeIf(String::isNotBlank)?.let { Text(it) }
                                TextButton(onClick = { linkedCounterId = if (linkedCounterId == counter.canonicalId) null else counter.canonicalId }) {
                                    Text(stringResource(com.gernalix.personalhub.core.hubcontext.R.string.hub_context_links_title))
                                }
                                if (linkedCounterId == counter.canonicalId) {
                                    com.gernalix.personalhub.core.hubcontext.HubContextLinks(
                                        HubEntityRef("since_when", "counter", counter.canonicalId),
                                    )
                                }
                                sourceRefsByCounter[counter.id]?.let { ref ->
                                    val (label, target) = sourceLinks[ref] ?: return@let
                                    val scopeValues = LocalHubValues.current
                                    val value = HubValue("source", label, ref, personalTag = ref.moduleId == "tags")
                                    val shared = scopeValues.index.matches(value.key).count { it.ref.moduleId == "since_when" } >= 2
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                                            if (shared) HubDescribedValue(value, MaterialTheme.typography.bodyLarge)
                                            else Text("↳ ${stringResource(sourceTypeRes(counter.sourceEntityType))} $label")
                                        }
                                        IconButton(onClick = {
                                            val intent = Intent(Intent.ACTION_VIEW, target.uri.toUri()).setPackage(context.packageName)
                                            target.activityClassName?.let { intent.setClassName(context.packageName, it) }
                                            context.startActivity(intent)
                                        }) {
                                            Icon(Icons.Filled.OpenInNew, stringResource(com.gernalix.personalhub.core.hubcontext.R.string.hub_open_detail))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (showCreate) key(mode, editing?.id, editing?.canonicalId) {
        com.gernalix.personalhub.sincewhen.SinceWhenEditorDialog(
            initial = editing,
            mode = mode,
            onDismiss = { showCreate = false },
            onSaved = { showCreate = false },
        )
    }
}

internal suspend fun deleteSinceWhenCounter(
    database: PersonalHubDatabase,
    displayed: SinceWhenCounterEntity,
): Boolean = withContext(Dispatchers.IO) {
    database.withTransaction {
        val dao = database.sinceWhenCounterDao()
        if (displayed.canonicalId.isBlank() || dao.get(displayed.id) != displayed) return@withTransaction false
        dao.delete(displayed)
        true
    }
}

private fun SinceWhenCounterEntity.sourceRef(): HubEntityRef? {
    val id = sourceEntityId?.takeIf { it.isNotBlank() } ?: return null
    val type = sourceEntityType?.split('/', limit = 3) ?: return null
    if (type.size != 2 || type.any { it.isBlank() }) return null
    return HubEntityRef(type[0], type[1], id)
}

private const val COUNTER_SOURCE_BATCH_SIZE = 400

private suspend fun loadCounterSourceLinks(refs: List<HubEntityRef>): Map<HubEntityRef, Pair<String, HubOpenTarget>> =
    withContext(Dispatchers.IO) {
        val first = refs.first()
        val adapter = availableCounterSource { HubContextRuntime.adapter(first.moduleId, first.entityKind) }
            ?: return@withContext emptyMap()
        buildMap {
            for (batch in refs.chunked(COUNTER_SOURCE_BATCH_SIZE)) {
                val ids = batch.mapTo(mutableSetOf()) { it.canonicalId }
                val summaries = availableCounterSource { adapter.summaries(ids) }
                    ?: if (ids.size == 1) emptyMap() else buildMap {
                        for (id in ids) availableCounterSource { adapter.summaries(setOf(id))[id] }?.let { put(id, it) }
                    }
                for (ref in batch) {
                    val summary = summaries[ref.canonicalId] ?: continue
                    if (summary.lifecycle == HubEntityLifecycle.DELETED) continue
                    val target = availableCounterSource { adapter.openTarget(ref.canonicalId) } ?: continue
                    put(ref, summary.label to target)
                }
            }
        }
    }

private suspend fun <T> availableCounterSource(read: suspend () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun formatSinceWhenDate(timestamp: Long): String = com.gernalix.personalhub.sincewhen.formatSinceWhenTimestamp(timestamp)

internal fun counterValues(row: SinceWhenCounterEntity, context: android.content.Context) = buildList {
    add(HubValue("counter.title", row.title))
    add(hubField("counter.mode", R.string.links_count_mode, context.getString(
        if (row.mode == CounterModes.COUNTDOWN) com.gernalix.personalhub.core.ui.R.string.countdown_title
        else R.string.since_when_title), row.mode))
    val units = runCatching { JSONArray(row.displayUnitsJson) }.getOrNull()
    if (units != null) for (i in 0 until units.length()) {
        val unit = units.optString(i)
        if (unit in setOf("YEARS", "MONTHS", "WEEKS", "DAYS", "HOURS", "MINUTES", "SECONDS")) {
            add(hubField("counter.unit", R.string.links_count_unit,
                unit.lowercase(java.util.Locale.ROOT).replaceFirstChar(Char::uppercase), unit))
        }
    }
    val color = row.colorArgb and 0xffffffffL
    val swatch = when (color) {
        0xFF007A79L -> R.string.links_teal
        0xFF3767A2L -> R.string.links_blue
        0xFF994D39L -> R.string.links_terracotta
        0xFF804199L -> R.string.links_violet
        else -> null
    }
    val name = swatch?.let(context::getString) ?: "ARGB " + color.toString(16).padStart(8, '0').uppercase(java.util.Locale.ROOT)
    add(hubField("counter.colour", R.string.links_count_colour, name, color.toString()))
    row.sourceEntityType?.takeIf(String::isNotBlank)?.let { type ->
        add(hubField("counter.source", R.string.links_count_origin, context.getString(sourceTypeRes(type)), type))
    }
    row.endTimestamp?.takeIf { it > row.initialTimestamp }?.let { add(hubDuration(it - row.initialTimestamp)) }
}

private fun sourceTypeRes(entityType: String?): Int = when (entityType) {
    "people/person" -> R.string.links_person
    "timer/quick_event_entry" -> R.string.since_when_source_event
    "timer/session" -> R.string.since_when_source_session
    "soldi/transaction" -> R.string.since_when_source_transaction
    "places/place" -> R.string.since_when_source_place
    "substances/substance" -> R.string.since_when_source_substance
    "tags/tag" -> R.string.since_when_source_tag
    else -> R.string.since_when_source_personalhub
}

@Composable
private fun counterDurationText(counter: SinceWhenCounterEntity, now: Long): String {
    val array = remember(counter.displayUnitsJson) { JSONArray(counter.displayUnitsJson) }
    val selected = remember(array) { (0 until array.length()).map { array.getString(it) }.toSet() }
    if (counter.mode == CounterModes.SINCE_WHEN && now < counter.initialTimestamp) {
        return stringResource(com.gernalix.personalhub.core.ui.R.string.counter_not_started)
    }
    val reference = counter.endTimestamp?.let { minOf(now, it) } ?: now
    val duration = CounterElapsed.between(counter.initialTimestamp, reference, selected, ZoneId.systemDefault())
    val resources = LocalResources.current
    val text = duration.parts.joinToString(" ") { (unit, amount) ->
        val plural = when (unit) {
            ChronoUnit.YEARS -> com.gernalix.personalhub.core.ui.R.plurals.counter_years
            ChronoUnit.MONTHS -> com.gernalix.personalhub.core.ui.R.plurals.counter_months
            ChronoUnit.WEEKS -> com.gernalix.personalhub.core.ui.R.plurals.counter_weeks
            ChronoUnit.DAYS -> com.gernalix.personalhub.core.ui.R.plurals.counter_days
            ChronoUnit.HOURS -> com.gernalix.personalhub.core.ui.R.plurals.counter_hours
            ChronoUnit.MINUTES -> com.gernalix.personalhub.core.ui.R.plurals.counter_minutes
            else -> com.gernalix.personalhub.core.ui.R.plurals.counter_seconds
        }
        resources.getQuantityString(plural, amount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), amount)
    }
    return (if (duration.negative) "−" else "") + text
}
