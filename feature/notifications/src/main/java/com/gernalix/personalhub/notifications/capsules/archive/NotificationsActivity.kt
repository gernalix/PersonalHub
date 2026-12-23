package com.gernalix.personalhub.notifications.capsules.archive

import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubRecordTags
import com.gernalix.personalhub.core.hubcontext.HubValueHost
import androidx.compose.runtime.mutableIntStateOf
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.notifications.R
import com.gernalix.personalhub.notifications.api.NotificationsRoute
import com.gernalix.personalhub.core.ui.HubTimeFormat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

class NotificationsActivity : ComponentActivity() {
    private var generation by mutableIntStateOf(0)
    private var navigationRevision by mutableIntStateOf(0)
    private var pendingEventId by mutableStateOf<Long?>(null)
    private var exportResult by mutableStateOf<Int?>(null)
    private var collectorSetting by mutableStateOf(CollectorSettingUiState())
    private val collectorOperations = Mutex()
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.sqlite3")) { uri ->
        if (uri != null) {
            // Caller chooses a local document provider; no network/sync transport exists here.
            lifecycleExport(uri)
        }
    }
    private fun lifecycleExport(uri: android.net.Uri) {
        lifecycleScope.launch { writeExport(uri) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        navigationRevision = savedInstanceState?.getInt(STATE_NAVIGATION_REVISION) ?: 0
        pendingEventId = if (savedInstanceState == null) requestedEvent(intent) else {
            savedInstanceState.getLong(STATE_EVENT, -1).takeIf { it > 0 }
        }
        setContent { com.gernalix.personalhub.core.ui.HubTheme { Surface {
            com.gernalix.personalhub.core.ui.ModuleHistoryHost("notifications", navigationRevision) {
            var conversations by remember { mutableStateOf(false) }
            var showAccessDisclosure by remember { mutableStateOf(false) }
            if (showAccessDisclosure) {
                AlertDialog(
                    onDismissRequest = { showAccessDisclosure = false },
                    title = { Text(stringResource(R.string.notification_access_title)) },
                    text = { Text(stringResource(R.string.notification_access_disclosure), modifier = Modifier.verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = {
                        showAccessDisclosure = false
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }) { Text(stringResource(R.string.notification_access_continue)) } },
                    dismissButton = { TextButton(onClick = { showAccessDisclosure = false }) {
                        Text(stringResource(R.string.notification_access_cancel))
                    } },
                )
            }
            if(conversations) ConversationsScreen(onBack={conversations=false}) else ArchiveScreen(generation, exportResult,
            initialEventId = pendingEventId,
            onInitialEventConsumed = { id -> if (pendingEventId == id) pendingEventId = null },
            collectorSetting = collectorSetting,
            onSetContinuity = ::setContinuity,
            onConversations={conversations=true},
            onExport={export.launch("notifications.sqlite")}, onPermission={showAccessDisclosure=true}, onBack={finish()}) } } } }
        observeContinuity()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedEvent(intent)?.let { id ->
            pendingEventId = id
            navigationRevision++
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_NAVIGATION_REVISION, navigationRevision)
        pendingEventId?.let { outState.putLong(STATE_EVENT, it) }
    }

    private fun requestedEvent(intent: Intent): Long? =
        intent.getLongExtra(NotificationsRoute.EXTRA_EVENT_ID, -1).takeIf { it > 0 }

    private companion object {
        const val STATE_EVENT = "notifications_pending_event"
        const val STATE_NAVIGATION_REVISION = "notifications_navigation_revision"
    }

    override fun onResume() {
        super.onResume()
        generation++
    }

    private fun observeContinuity() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var applyAfterResume = true
                ArchiveStore.continuityChanges.collectLatest {
                    collectorOperations.withLock {
                        try {
                            val choice = withContext(Dispatchers.IO) {
                                if (applyAfterResume) CollectorContinuity.applyCurrentChoice(applicationContext)
                                else CollectorContinuity.enabled(applicationContext)
                            }
                            applyAfterResume = false
                            collectorSetting = collectorSetting.copy(enabled = choice, readFailed = false)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            collectorSetting = collectorSetting.copy(readFailed = true)
                        }
                    }
                }
            }
        }
    }

    private fun setContinuity(enabled: Boolean) {
        if (collectorSetting.saving || collectorSetting.enabled == null) return
        collectorSetting = collectorSetting.copy(saving = true, saveFailed = false)
        lifecycleScope.launch {
            try {
                collectorOperations.withLock {
                    val choice = withContext(Dispatchers.IO) {
                        CollectorContinuity.setEnabled(applicationContext, enabled)
                    }
                    collectorSetting = collectorSetting.copy(enabled = choice, readFailed = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                collectorSetting = collectorSetting.copy(saveFailed = true)
            } finally {
                collectorSetting = collectorSetting.copy(saving = false)
            }
        }
    }

    internal suspend fun writeExport(uri: android.net.Uri) {
        exportResult = withContext(Dispatchers.IO) {
            try { check(uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents")); contentResolver.openOutputStream(uri,"w")!!.use { ArchiveStore.get(this@NotificationsActivity).export(it) }; R.string.export_ok }
            catch (_: Exception) { R.string.archive_error }
        }
    }
}

internal data class CollectorSettingUiState(
    val enabled: Boolean? = null,
    val saving: Boolean = false,
    val readFailed: Boolean = false,
    val saveFailed: Boolean = false,
)

@Composable
internal fun ArchiveScreen(
    generation: Int,
    exportResult: Int?,
    onExport: () -> Unit,
    onPermission: () -> Unit,
    onBack: () -> Unit,
    onConversations: () -> Unit,
    collectorSetting: CollectorSettingUiState,
    onSetContinuity: (Boolean) -> Unit,
    initialEventId: Long? = null,
    onInitialEventConsumed: (Long) -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { ArchiveStore.get(context) }
    val changed by ArchiveStore.changes.collectAsState()
    var reminders by remember { mutableStateOf(false) }
    if (reminders) RemindersDialog { reminders = false }
    var search by remember { mutableStateOf("") }; var app by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") }; var until by remember { mutableStateOf("") }
    val pages = remember(search, app, from, until) { ArchivePageState<ArchiveEvent, Long>() }
    val query = search
    val sourceApp = app
    val fromText = from
    val untilText = until
    LoadArchivePages(pages, changed, ArchiveEvent::id) { before ->
        val (start, end) = archiveDateBounds(fromText, untilText)
        store.queryPage(query, sourceApp, start, end, before)
    }

    var apps by remember { mutableStateOf(emptyList<String>()) }
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var selected by remember { mutableStateOf<ArchiveEvent?>(null) }
    var detailFailed by remember { mutableStateOf(false) }
    val links = remember(pages.rows, selected) {
        buildSet {
            (pages.rows + listOfNotNull(selected)).forEach { row ->
                val packageName = row.snapshot.value("package")
                add(ArchiveLink(packageName, app = packageName, events = true))
                add(row.eventLink(context))
            }
            selected?.channelLink()?.let(::add)
            selected?.let { addAll(it.properties(context)) }
        }
    }
    val action = archiveActions(store, changed, links)
    val phrases = remember(store, changed) { ArchivePhraseLookup(store) }
    val selectPhrase = rememberPhraseAction(store, changed)
    LaunchedEffect(initialEventId) {
        initialEventId?.let {
            selectedId = it
            detailFailed = false
            onInitialEventConsumed(it)
        }
    }
    LaunchedEffect(selectedId) {
        val id = selectedId ?: return@LaunchedEffect
        if (selected?.id == id) return@LaunchedEffect
        trackArchiveOperation({ failed ->
            detailFailed = failed
            if (failed) selectedId = null
        }) {
            selected = checkNotNull(withContext(Dispatchers.IO) { store.event(id) })
        }
    }
    val granted = remember(generation) { CollectorContinuity.granted(context) }
    val status = context.getSharedPreferences("notification_status",0)
    var statusGeneration by remember { mutableIntStateOf(0) }
    DisposableEffect(status) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> statusGeneration++ }
        status.registerOnSharedPreferenceChangeListener(listener)
        onDispose { status.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val connected = remember(statusGeneration) { status.getBoolean("connected", false) }
    val continuityError = remember(statusGeneration) { status.getBoolean("continuity_error", false) }
    LaunchedEffect(generation, changed) {
        try {
            apps = withContext(Dispatchers.IO) { store.apps() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The event list is still usable without the app filter menu.
            apps = emptyList()
        }
    }
    val owners = remember(pages.rows, selectedId) {
        (pages.rows.map { it.id } + listOfNotNull(selectedId)).distinct().map { HubEntityRef("notifications", "event", it.toString()) }
    }
    HubValueHost(revision = owners, load = { owners.forEach(::request) }) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row { TextButton(onClick=onBack){Text(stringResource(R.string.back))}; Text(stringResource(R.string.notifications_title),style=MaterialTheme.typography.titleLarge) }
        var settings by rememberSaveable { mutableStateOf(false) }
        var menu by remember { mutableStateOf(false) }
        var dates by rememberSaveable { mutableStateOf(false) }
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick=onConversations) { Text(stringResource(R.string.conversations_title)) }
                        TextButton(onClick={reminders = true}) { Text(stringResource(R.string.ph_reminders)) }
                    }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(stringResource(if(granted) R.string.permission_on else R.string.permission_off), Modifier.weight(1f))
                        TextButton(onClick = { settings = !settings }) {
                            Text(stringResource(if (settings) R.string.hide_access else R.string.show_access))
                        }
                    }
                    if (settings) {
                        TextButton(onClick=onPermission) { Text(stringResource(R.string.permission_settings)) }
                        Text(stringResource(R.string.collector_mode_help), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick=onExport) { Text(stringResource(R.string.export_local)) }
                    }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(
                            checked = collectorSetting.enabled == true,
                            enabled = collectorSetting.enabled != null && !collectorSetting.saving,
                            onCheckedChange = onSetContinuity,
                        )
                        Text(stringResource(R.string.collector_mode), modifier = Modifier.weight(1f))
                    }
                    if (collectorSetting.readFailed || collectorSetting.saveFailed) Text(stringResource(R.string.collector_mode_setting_error))
                    if (continuityError) Text(stringResource(R.string.collector_mode_error))
                    if (granted && !connected) Text(stringResource(R.string.listener_waiting))
                    Text(stringResource(R.string.archive_limits),style=MaterialTheme.typography.bodySmall)
                    if (pages.failed || detailFailed || status.getBoolean("capture_error",false)) Text(stringResource(R.string.archive_error))
                    if (status.getBoolean("visuals_limited",false)) Text(stringResource(R.string.archive_visuals_limited))
                    exportResult?.let { Text(stringResource(it)) }
                    com.gernalix.personalhub.core.ui.HubSearchField(search,{search=it},label=stringResource(R.string.search),singleLine=false,modifier=Modifier.fillMaxWidth())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box {
                            TextButton(onClick={menu=true}) { Text(if(app.isBlank()) stringResource(R.string.all_apps) else app) }
                            DropdownMenu(menu,{menu=false}) {
                                DropdownMenuItem(text={Text(stringResource(R.string.all_apps))},onClick={app="";menu=false})
                                apps.forEach { value -> DropdownMenuItem(text={Text(value)},onClick={app=value;menu=false}) }
                            }
                        }
                        if (from.isBlank() && until.isBlank()) TextButton(onClick = { dates = !dates }) {
                            Text(stringResource(if (dates) R.string.hide_dates else R.string.show_dates))
                        }
                    }
                    if (dates || from.isNotBlank() || until.isNotBlank()) {
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(from,{from=it},label={Text(stringResource(R.string.date_from))},modifier=Modifier.weight(1f),singleLine=true)
                            OutlinedTextField(until,{until=it},label={Text(stringResource(R.string.date_until))},modifier=Modifier.weight(1f),singleLine=true)
                        }
                    }
                }
            }
            items(pages.rows,key={it.id}) { row -> Card(Modifier.fillMaxWidth().clickable {
                detailFailed = false
                selected = row
                selectedId = row.id
            }) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ArchiveVisuals(row)
                val title = row.snapshot.value("title")
                if (title.isNotBlank()) ArchiveText(title, phrases, selectPhrase, MaterialTheme.typography.titleMedium)
                val body = row.snapshot.value("text").ifBlank { row.snapshot.value("bigText") }
                if (body.isNotBlank()) ArchiveText(body, phrases, selectPhrase)
                EventFields(row, action)
                HubRecordTags(HubEntityRef("notifications", "event", row.id.toString()))
            } } }
            item {
                if (pages.failed) {
                    TextButton(onClick = pages::retry, enabled = !pages.loading) { Text(stringResource(R.string.retry)) }
                } else if (pages.hasMore) {
                    TextButton(onClick = pages::requestMore, enabled = !pages.loading) { Text(stringResource(R.string.more)) }
                } else if (!pages.loading && pages.rows.isEmpty()) {
                    Text(stringResource(R.string.no_events))
                }
            }
        }
    }
    val closeDetail = { selectedId = null; selected = null }
    selected?.takeIf { it.id == selectedId }?.let { row ->
        AlertDialog(onDismissRequest = closeDetail, title = { Text(stringResource(R.string.event_detail)) }, text = {
            LazyColumn {
                item { EventFields(row, action, channel = true) }
                item { HubRecordTags(HubEntityRef("notifications", "event", row.id.toString())) }
                item { Column { ArchiveVisuals(row); Text(visibleSnapshot(row.snapshot)) } }
            }
        }, confirmButton = { TextButton(onClick = closeDetail) { Text(stringResource(R.string.close)) } })
    }
    }
}
internal fun archiveDateBounds(from: String, until: String, zone: ZoneId = ZoneId.systemDefault()): Pair<String,String> =
    (if(from.isBlank()) "" else LocalDate.parse(from).atStartOfDay(zone).toInstant().toString()) to
    (if(until.isBlank()) "" else LocalDate.parse(until).plusDays(1).atStartOfDay(zone).toInstant().toString())
internal fun eventTime(event: ArchiveEvent): String = HubTimeFormat.dateTime(Instant.parse(event.snapshot.getString("captured")).toEpochMilli())
internal fun kindLabel(kind: String): Int = when(kind) { "POSTED"->R.string.posted; "UPDATED"->R.string.updated; "REMOVED"->R.string.removed;else->R.string.observed }
