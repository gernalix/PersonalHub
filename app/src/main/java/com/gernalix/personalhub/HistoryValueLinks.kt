package com.gernalix.personalhub

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import com.example.multitimetracker.hub.loadTimerValues
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubResultCardRow
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.notifications.api.NotificationsHistory
import com.gernalix.sostanze.hub.loadSubstanceValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Each linked view has its own cursor and no inherited time range, search text or page boundary. */
internal data class HistorySelection(
    val label: String,
    val filter: HistoryQueryCapsule.Filter,
    val records: Boolean = false,
    val entity: HubEntityRef? = null,
) {
    override fun toString() = "HistorySelection"
}

internal val LocalHistorySelection = compositionLocalOf<HistorySelection?> { null }
private val lookups = Dispatchers.IO.limitedParallelism(2)
private val LocalHistoryValues = compositionLocalOf<HistoryValues?> { null }

private class HistoryValues(val open: (HistorySelection) -> Unit) {
    private val cache = mutableStateMapOf<Pair<HistoryQueryCapsule.Filter, Boolean>, Boolean>()
    private val pending = mutableSetOf<Pair<HistoryQueryCapsule.Filter, Boolean>>()

    suspend fun check(context: Context, link: HistorySelection) {
        val key = link.filter to link.records
        if (key in cache || !pending.add(key)) return
        try {
            cache[key] = withContext(lookups) {
                val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
                val filter = link.filter
                val groups = when {
                    link.records -> HistoryQueryCapsule.records(db, filter, limit = 2).groups.size
                    filter.operation?.source == "notifications" -> 0
                    else -> HistoryQueryCapsule.page(db, filter, limit = 2).groups.size
                }
                if (groups >= 2) true
                else if (!link.records && filter.attribute == null && (filter.modules == setOf("notifications") ||
                    filter.operation?.source == "notifications" || filter.fromMs != null)) {
                    groups + NotificationsHistory.query(context, "", filter.fromMs, filter.toMs, null, null, 2, filter.operation?.value).size >= 2
                } else false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cache[key] = false
        } finally {
            pending.remove(key)
        }
    }

    fun action(link: HistorySelection?): (() -> Unit)? =
        if (link != null && cache[link.filter to link.records] == true) ({ open(link) }) else null
}

@Composable
internal fun HistoryValueHost(
    entries: List<ActivityUiItem>, records: Boolean, generation: Long, archiveRevision: Long, content: @Composable () -> Unit,
) {
    val current = LocalHistorySelection.current
    var selected by remember { mutableStateOf<HistorySelection?>(null) }
    val values = remember(generation, archiveRevision, entries) { HistoryValues { selected = it } }
    val modules = remember(entries, records) {
        if (records) entries.mapTo(mutableSetOf()) { it.moduleId }.intersect(setOf("timer", "substances")) else emptySet()
    }
    CompositionLocalProvider(LocalHistoryValues provides values) {
        // An audit entry shows the tags of its actual target, never inferred from its title.
        val targets = remember(entries) { entries.mapNotNull { it.navigationRef }.filter { it.moduleId != "wordpulse" }.toSet() }
        if (modules.isEmpty() && current?.entity == null && targets.isEmpty()) content()
        else HubValueHost(revision = Triple(modules, targets, current?.entity), load = { context ->
            targets.forEach(::request)
            if ("timer" in modules) loadTimerValues(context)
            if ("substances" in modules) loadSubstanceValues(context)
            current?.entity?.let(::request)
        }, content = content)
    }
    selected?.let { link ->
        HubInputDialog(onDismissRequest = { selected = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalHistorySelection provides link) {
                    HubHistorySearchScreen(
                        onBack = { selected = null },
                        scopeModuleId = link.filter.modules?.singleOrNull(),
                        initialEntityKind = link.filter.entityKind,
                        initialEntityId = link.filter.entityId,
                        initialFromMs = link.filter.fromMs, initialToMs = link.filter.toMs,
                    )
                }
            }
        }
    }
}

internal fun LazyListScope.relatedRecords(
    target: HubEntityRef, profile: String, dismiss: () -> Unit, index: HubValueIndex, sections: HubResultSections,
) {
    index.matches(HubValueKey.Entity(target)).groupBy { it.groupModule }.forEach { (module, rows) ->
        hubValueGroup(sections, module, rows, profile, dismiss = dismiss)
    }
}

/** Only an entity's linked results share the module outline. The normal history timeline stays unchanged. */
internal fun LazyListScope.historyResultItem(
    key: String, grouped: Boolean, last: Boolean = false, content: @Composable () -> Unit,
) {
    item(key = key) {
        if (grouped) HubResultCardRow("history", last, divider = false) {
            Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) { content() }
        } else content()
    }
}

internal data class HistoryLinks(
    val module: Pair<String, (() -> Unit)?>,
    val operation: Pair<String, (() -> Unit)?>?,
    val entity: Pair<String, (() -> Unit)?>?,
    val details: List<Pair<HistoryDetail, (() -> Unit)?>> = emptyList(),
)

private val visibleVerb = Regex("""^(?:Added|Updated|Changed|Created|Edited|Removed|Restored|Deleted|Started|Stopped|Recorded|Archived|Assigned|Linked|Renamed|Resumed|Cancelled|Undid|Discarded|Applied)\b""")

@Composable
internal fun rememberHistoryLinks(item: ActivityUiItem, expanded: Boolean, moduleName: String): HistoryLinks {
    val values = LocalHistoryValues.current
    val current = LocalHistorySelection.current
    val context = LocalContext.current.applicationContext
    val module = HistorySelection(moduleName, HistoryQueryCapsule.Filter(modules = setOf(item.moduleId)), item.isRecord)
    val operation = item.operation?.let {
        val title = it.value.substringAfterLast('.').replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase)
        HistorySelection(title, HistoryQueryCapsule.Filter(operation = it))
    }
    val ref = item.navigationRef
    val name = if (item.isRecord) item.title else item.title.substringAfterLast('“', "").substringBefore('”')
    val entity = ref?.takeIf { it.canonicalId.isNotBlank() && it.entityKind !in setOf("event", "chain", "alert") }?.let {
        HistorySelection(name.ifBlank { it.entityKind.replace('_', ' ').replaceFirstChar(Char::uppercase) },
            HistoryQueryCapsule.Filter(entityKind = "${it.moduleId}/${it.entityKind}", entityId = it.canonicalId), entity = it)
    }
    val verb = visibleVerb.find(item.title)?.value
    val details = remember(item, expanded) { if (expanded) historyMetadata(context,item) else emptyList() }
    LaunchedEffect(values, item.id, expanded, details) {
        if (values == null || item.moduleId == "wordpulse") return@LaunchedEffect
        if (expanded) values.check(context, module)
        if (operation != null && (expanded || verb != null)) values.check(context, operation)
        if (entity != null && (expanded || name.isNotEmpty())) values.check(context, entity)
        for (detail in details) values.check(context, detail.selection)
    }
    fun action(link: HistorySelection?): (() -> Unit)? = if (item.moduleId == "wordpulse" ||
        (current?.filter == link?.filter && current?.records == link?.records)) null else values?.action(link)
    return HistoryLinks(moduleName to action(module), operation?.let { it.label to action(it) }, entity?.let { it.label to action(it) },
        details.map { it to action(it.selection) })
}

@Composable
internal fun HistoryLinkedTitle(
    item: ActivityUiItem, links: HistoryLinks, time: String, modifier: Modifier, expanded: Boolean,
) {
    val scope = LocalHubValues.current
    val fields = item.navigationRef?.let(scope.index::fields).orEmpty()
    val recordValue = fields.firstOrNull { it.field == "timer.activity" || it.field == "substance" }
    val verb = visibleVerb.find(item.title)
    val op = links.operation?.second
    val entity = links.entity
    val start = item.title.lastIndexOf('“')
    val style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val ref = item.navigationRef
    val role = ref?.let { hubEntityRole(it.moduleId, it.entityKind) } ?: HubFieldRole.Record
    val entityInTitle = entity?.second != null && start >= 0 && item.title.startsWith("“${entity.first}”", start)
    if (op == null && !entityInTitle && !item.isRecord) {
        androidx.compose.material3.Text("${item.title} · $time", modifier, style = style, maxLines = if (expanded) 6 else 3,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        return
    }
    HubFieldFlow(modifier) {
        if (item.isRecord) {
            HubRoleLink(role, item.title, scope.action(recordValue) ?: entity?.second, style)
        } else {
            var offset = 0
            if (verb != null && op != null) {
                HubRoleLink(HubFieldRole.Operation, verb.value, op, style)
                offset = verb.range.last + 1
            }
            if (entityInTitle && entity != null && start >= offset) {
                val before = item.title.substring(offset, start).trim()
                if (before.isNotEmpty()) androidx.compose.material3.Text(before, style = style)
                HubRoleLink(role, entity.first, entity.second, style)
                offset = start + entity.first.length + 2
            }
            item.title.substring(offset).trim().takeIf(String::isNotEmpty)?.let {
                androidx.compose.material3.Text(it, style = style)
            }
        }
        androidx.compose.material3.Text(time, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun HistoryLinkedDetails(item: ActivityUiItem, links: HistoryLinks) {
    if (item.moduleId == "wordpulse") return
    HubFieldFlow {
        val style = MaterialTheme.typography.labelMedium
        HubRoleLink(HubFieldRole.Module, links.module.first, links.module.second, style)
        links.operation?.takeUnless { visibleVerb.containsMatchIn(item.title) }?.let {
            HubRoleLink(HubFieldRole.Operation, it.first, it.second, style)
        }
        links.entity?.takeUnless { !item.isRecord && item.title.contains("“${it.first}”") }?.let {
            HubRoleLink(item.navigationRef?.let { ref -> hubEntityRole(ref.moduleId, ref.entityKind) } ?: HubFieldRole.Record,
                it.first, it.second, style)
        }
    }
    HubFieldFlow {
        for ((detail, open) in links.details) {
            if (open == null && detail.repeatedOnly) continue
            androidx.compose.foundation.layout.Column {
                androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(detail.caption),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HubRoleLink(detail.role,detail.selection.label,open,MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (item.isRecord && item.navigationRef != null) {
        val secondary = LocalHubValues.current.index.fields(item.navigationRef)
            .filter { (it.captionRes != 0 && it.field != "calendar.date") ||
                it.field in setOf("linked","dose","doctor","macro","substances.type","substances.prn","template") }
        if (secondary.isNotEmpty()) HubFieldFlow {
            secondary.forEach { HubDescribedValue(it) }
        }
    }
}
