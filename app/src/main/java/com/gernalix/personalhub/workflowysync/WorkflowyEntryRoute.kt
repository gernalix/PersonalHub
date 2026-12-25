package com.gernalix.personalhub.workflowysync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import com.gernalix.personalhub.HubDeepLinkActivity
import com.gernalix.personalhub.R
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.hubcontext.WorkflowyIntegrationSettings
import com.gernalix.personalhub.core.hubcontext.WorkflowyNavigation
import com.gernalix.personalhub.core.ui.HubLoadingPane
import com.gernalix.personalhub.core.ui.HubMessagePane
import com.gernalix.personalhub.core.ui.HubOutlinedTextField
import com.gernalix.personalhub.resolveEntityIntent
import com.gernalix.personalhub.sesso.api.EncounterValueSource
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val home = HubEntityRef("hub", "workflowy", "home")
private val humanDate = DateTimeFormatter.ofPattern("EEE, d MMM uuuu", Locale.ENGLISH)

internal fun workflowyEntryAllowed(uri: Uri, target: HubDeepLinkContract.EntityTarget, profile: String): Boolean {
    val ref = target.ref
    if (target.action != HubDeepLinkContract.ACTION_VIEW || uri != scopedUri(profile, ref)) return false
    if (ref.moduleId == "hub" && ref.entityKind == "workflowy") {
        return ref == home || IndexedEvent.parse(ref) != null ||
            runCatching { LocalDate.parse(ref.canonicalId).toString() == ref.canonicalId }.getOrDefault(false)
    }
    return collections.any { (module, kinds) -> ref.moduleId == module.host && ref.entityKind in kinds }
}

internal fun openSyncedEntries(context: Context, ref: HubEntityRef = home) {
    val uri = scopedUri(DatabaseProfiles.activeProfileId(context), ref)
    context.startActivity(Intent(context, HubDeepLinkActivity::class.java).setAction(Intent.ACTION_VIEW).setData(uri))
}

private data class EntryRow(
    val entry: SyncEntry, val text: String, val date: String?, val url: String?,
    val related: List<SyncEntry>,
)

private data class Outline(val heading: String, val detail: Boolean, val rows: List<EntryRow>)

private fun loadOutline(context: Context, profile: String, request: HubEntityRef): Outline? = DatabaseGate.accessIfOpen {
    if (profile != DatabaseProfiles.activeProfileId(context)) return@accessIfOpen null
    val zone = WorkflowyExportRuntime.zone(context)
    val entries = WorkflowyProjection.snapshot(context, LocalDate.parse(WorkflowyExportRuntime.startDate(context)), zone)
        ?: return@accessIfOpen null
    val lookup = IndexedEvent.parse(request)
    val ref = if (lookup == null) request else lookup.resolve(entries)?.ref ?: return@accessIfOpen null
    val byKey = entries.associateBy { it.key }
    val renderer = WorkflowyPresentation(zone, profile, byKey, emptyMap())
    val detail = ref.moduleId != "hub"
    val date = if (detail || ref == home) null else LocalDate.parse(ref.canonicalId)
    val subset = when {
        detail -> listOf(entries.singleOrNull { it.ref == ref } ?: return@accessIfOpen null)
        date != null -> entries.filter { ref.canonicalId in it.days(zone) }.sortedBy { it.timestamp }
        else -> entries.sortedWith(compareByDescending<SyncEntry> { it.timestamp }.thenBy { it.title.lowercase(Locale.ROOT) })
    }
    val links = WorkflowyNavigation.links(context, subset.map { it.ref })
    val rows = subset.map { entry ->
        val related = entry.related.mapNotNull(byKey::get)
        fun target(kind: String) = related.firstOrNull { it.kind == kind }?.title?.let(TextUtils::htmlEncode)
        val title = renderer.title(entry, target("person"), target("place"))
        EntryRow(entry, HtmlCompat.fromHtml(title, HtmlCompat.FROM_HTML_MODE_COMPACT).toString(),
            entry.timestamp?.let { Instant.ofEpochMilli(it).atZone(zone).format(humanDate) }, links[entry.ref], related)
    }
    Outline(date?.format(humanDate) ?: if (detail) collections.getValue(rows.single().entry.module).getValue(ref.entityKind)
        else "Workflowy", detail, rows)
}

/** The exported route only reads the active opt-in projection. It cannot change
 * profile, enable export, access arbitrary tables, edit or request a remote write. */
@Composable
internal fun WorkflowyEntryRoute(uri: Uri, target: HubDeepLinkContract.EntityTarget, onBack: () -> Unit) {
    val context = LocalContext.current
    var failed by remember(uri) { mutableStateOf(false) }
    var outline by remember(uri) { mutableStateOf<Outline?>(null) }
    val profile = remember(uri) { DatabaseProfiles.activeProfileId(context) }
    LaunchedEffect(uri) {
        val ref = target.ref
        if (!workflowyEntryAllowed(uri, target, profile) || !WorkflowyIntegrationSettings.isEnabled(context) ||
            !WorkflowyExportRuntime.isEnabled(context)
        ) {
            failed = true
            return@LaunchedEffect
        }
        try {
            if (ref.moduleId == "hub" || ref.entityKind in setOf("initiative", "visit")) {
                outline = withContext(Dispatchers.IO) { loadOutline(context, profile, ref) }
                failed = outline == null || profile != DatabaseProfiles.activeProfileId(context)
            } else {
                val intent = if (ref.moduleId == "sesso") EncounterValueSource.intent(context, profile, ref)
                    else resolveEntityIntent(context, ref, HubDeepLinkContract.ACTION_VIEW)
                if (intent != null && profile == DatabaseProfiles.activeProfileId(context)) {
                    context.startActivity(intent)
                    onBack()
                } else failed = true
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    when {
        failed -> HubMessagePane(stringResource(R.string.deep_link_entity_unavailable),
            actionLabel = stringResource(R.string.deep_link_back), onAction = onBack)
        outline == null -> HubLoadingPane()
        else -> key(uri) { OutlineScreen(requireNotNull(outline), onBack) }
    }
}

@Composable
private fun OutlineScreen(outline: Outline, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val visible = remember(outline, query) {
        outline.rows.filter { row -> listOfNotNull(row.text, row.entry.module.label, row.date).any { it.contains(query.trim(), true) } }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.deep_link_back)) }
            Text(outline.heading, style = MaterialTheme.typography.titleLarge)
        }
        if (!outline.detail) {
            HubOutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.workflowy_find_entry)) })
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (visible.isEmpty()) item { Text(stringResource(R.string.workflowy_no_entries)) }
            items(visible, key = { it.entry.key }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(listOfNotNull(row.entry.module.label, row.date).joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(row.text, style = MaterialTheme.typography.titleMedium)
                        if (outline.detail) {
                            row.entry.details.forEach { Text(it.text) }
                            row.related.forEach { related ->
                                TextButton(onClick = { openSyncedEntries(context, related.ref) }) { Text(related.title) }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!outline.detail) TextButton(onClick = { openSyncedEntries(context, row.entry.ref) }) {
                                Text(stringResource(R.string.workflowy_view_entry))
                            }
                            row.url?.let { url ->
                                OutlinedButton(onClick = { scope.launch { WorkflowyNavigation.open(context, row.entry.ref, url) } }) {
                                    Text(stringResource(R.string.workflowy_open_original))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
