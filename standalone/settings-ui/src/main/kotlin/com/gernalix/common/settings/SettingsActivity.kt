package com.gernalix.common.settings

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon as ShortcutIcon
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gernalix.common.backup.BackupStatus
import com.gernalix.common.storage.EpochMillis

internal enum class Page(val title: Int) {
    HOME(R.string.settings_title), GUIDE(R.string.guide_title), PROFILES(R.string.profiles_title),
    BACKUP(R.string.backup_title), HISTORY(R.string.history_title), PRIVACY(R.string.privacy_title),
    SHORTCUTS(R.string.shortcuts_title), DIAGNOSTICS(R.string.diagnostics), PRODUCT(R.string.settings_title),
}

/** This product's palette is shared by the settings, domain screens and UI tests. */
@Composable
fun ProductTheme(content: @Composable () -> Unit) {
    val brand = colorResource(R.color.product_color)
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(
        primary = lerp(brand, Color.White, .64f), primaryContainer = lerp(brand, Color.Black, .30f),
        onPrimaryContainer = Color.White, onPrimary = Color(0xFF121619),
        surface = Color(0xFF111519), surfaceContainerLow = Color(0xFF1B2024),
        surfaceContainerHigh = Color(0xFF242B31), onSurface = Color(0xFFEDF3F3),
        onSurfaceVariant = Color(0xFFCFD7DA), outline = Color(0xFF8F9DA0),
    ) else lightColorScheme(
        primary = brand, primaryContainer = lerp(brand, Color.White, .87f),
        onPrimaryContainer = lerp(brand, Color.Black, .55f), onPrimary = Color.White,
        surface = Color(0xFFF6F7F8), surfaceContainerLow = Color.White,
        surfaceContainerHigh = Color.White, onSurface = Color(0xFF172224),
        onSurfaceVariant = Color(0xFF455153), outline = Color(0xFF697474),
    )
    MaterialTheme(
        colorScheme = scheme.copy(
            secondary = scheme.primary,
            onSecondary = scheme.onPrimary,
            secondaryContainer = scheme.primaryContainer,
            onSecondaryContainer = scheme.onPrimaryContainer,
        ),
        content = content,
    )
}

class SettingsActivity : ComponentActivity() {
    private val host get() = application as SettingsApplication
    private val model by viewModels<SettingsModel>()
    private val product by lazy { applicationInfo.loadLabel(packageManager).toString() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        enableEdgeToEdge()
        val openBackup = intent.action == packageName + ".BACKUP_SETTINGS"
        setContent {
            ProductTheme { Settings(openBackup) }
        }
    }

    override fun onResume() {
        super.onResume()
        model.refresh()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Settings(openBackup: Boolean) {
        var page by rememberSaveable { mutableStateOf(if (openBackup) Page.BACKUP else Page.HOME) }
        val state by model.state.collectAsStateWithLifecycle()
        val data = state.snapshot
        val historyScroll = key(data?.revision, state.historyQuery) { rememberLazyListState() }
        val messages = remember { SnackbarHostState() }
        val message = state.message?.let { stringResource(it) }
        LaunchedEffect(message) {
            if (message != null) {
                messages.showSnackbar(message, withDismissAction = true)
                model.clearMessage()
            }
        }
        fun navigate(destination: Page) {
            messages.currentSnackbarData?.dismiss()
            model.clearMessage()
            if (page == Page.PRODUCT) model.refresh()
            page = destination
            if (destination == Page.HISTORY) model.history(true)
        }
        BackHandler(page != Page.HOME) { navigate(Page.HOME) }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            snackbarHost = { SnackbarHost(messages) },
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text(stringResource(if (page == Page.PRODUCT) host.productSettings?.title ?: page.title else page.title)) },
                        navigationIcon = {
                            if (page != Page.HOME) IconButton({ navigate(Page.HOME) }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                            }
                        },
                    )
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
                val width = Modifier.widthIn(max = 660.dp).fillMaxWidth()
                if (data == null) {
                    Column(width.padding(20.dp)) {
                        Detail(stringResource(if (state.busy) R.string.loading else R.string.read_failed))
                        if (!state.busy) Action(R.string.retry, onClick = model::refresh)
                    }
                } else if (page == Page.HISTORY) {
                    History(width, state, model, historyScroll)
                } else key(page) {
                    Column(width.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when (page) {
                            Page.HOME -> Home(product, data, state.busy, ::navigate)
                            Page.GUIDE -> Guide(::navigate)
                            Page.PROFILES -> Profiles(data.profiles, model, state.busy)
                            Page.BACKUP -> Backup(product, data, model, state.busy)
                            Page.PRIVACY -> Privacy()
                            Page.SHORTCUTS -> Shortcuts()
                            Page.DIAGNOSTICS -> Diagnostics(data, model, state.busy)
                            Page.PRODUCT -> key(data.serviceScope) {
                                host.productSettings?.Content(host.backups.profiles, data.profiles.active.id, data.serviceScope)
                            }
                            Page.HISTORY -> Unit
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Home(title: String, data: SettingsSnapshot, busy: Boolean, navigate: (Page) -> Unit) {
        Panel(highlight = true) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = colorResource(R.color.product_color), shape = MaterialTheme.shapes.medium) {
                    Image(painterResource(R.drawable.product_mark), null, Modifier.size(40.dp))
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            }
            Text(stringResource(R.string.overview_active, data.profiles.active.name), style = MaterialTheme.typography.titleMedium)
            Detail(stringResource(R.string.device_ready))
        }
        Route(R.string.guide_title, stringResource(R.string.guide_summary)) { navigate(Page.GUIDE) }
        Heading(R.string.local_title)
        Panel {
            Route(R.string.profiles_title, stringResource(R.string.profiles_summary)) { navigate(Page.PROFILES) }
            HorizontalDivider()
            Route(R.string.backup_title, backupSummary(data.backup)) { navigate(Page.BACKUP) }
            HorizontalDivider()
            Route(R.string.history_title, stringResource(R.string.history_summary)) { navigate(Page.HISTORY) }
        }
        val extra = host.productSettings
        if (extra != null || data.services.isNotEmpty()) Heading(R.string.optional_services)
        if (extra != null) Panel {
            Route(extra.title, stringResource(extra.summary)) { navigate(Page.PRODUCT) }
        }
        data.services.forEach { (service, enabled) ->
            var consent by remember { mutableStateOf(false) }
            fun toggle(next: Boolean) {
                val app = applicationContext
                model.execute(if (next) R.string.service_enabled else R.string.service_disabled, R.string.service_failed) {
                    service.setEnabled(app, next, data.serviceScope)
                }
            }
            Panel {
                Toggle(service.title, enabled, !busy) { if (it) consent = true else toggle(false) }
                Detail(service.integration.description)
                if (enabled) Action(R.string.configure, !busy) {
                    if (service.enabled(applicationContext)) service.integration.configure(this@SettingsActivity)
                }
            }
            if (consent) Confirm(stringResource(R.string.enable_service, service.title), service.integration.description,
                R.string.confirm, { consent = false }) { toggle(true) }
        }
        Route(R.string.shortcuts_title, stringResource(R.string.shortcuts_summary)) { navigate(Page.SHORTCUTS) }
        Route(R.string.privacy_title, stringResource(R.string.privacy_summary)) { navigate(Page.PRIVACY) }
        Route(R.string.diagnostics, stringResource(R.string.diagnostic_summary)) { navigate(Page.DIAGNOSTICS) }
    }

    @Composable
    private fun Shortcuts() {
        val manager = getSystemService(ShortcutManager::class.java)
        if (manager?.isRequestPinShortcutSupported != true) {
            Detail(stringResource(R.string.shortcuts_unavailable))
            return
        }
        fun pin(backup: Boolean) {
            val intent = Intent(this, SettingsActivity::class.java).setAction(
                if (backup) packageName + ".BACKUP_SETTINGS" else Intent.ACTION_MAIN)
            val shortcut = ShortcutInfo.Builder(this, if (backup) "backup" else "settings")
                .setShortLabel(getString(if (backup) R.string.shortcut_copy_label else R.string.shortcut_label, product))
                .setIcon(ShortcutIcon.createWithResource(this, R.drawable.ic_settings))
                .setIntent(intent).build()
            if (!runCatching { manager.requestPinShortcut(shortcut, null) }.getOrDefault(false))
                Toast.makeText(this, R.string.shortcut_error, Toast.LENGTH_SHORT).show()
        }
        Panel {
            Detail(stringResource(R.string.shortcut_info))
            Action(R.string.shortcut_settings) { pin(false) }
            Action(R.string.shortcut_backup) { pin(true) }
        }
    }
}

@Composable
private fun Guide(navigate: (Page) -> Unit) {
    @Composable fun Step(title: Int, description: Int, action: Int, next: Page) {
        Panel {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Detail(stringResource(description))
            Action(action) { navigate(next) }
        }
    }
    Step(R.string.setup_local, R.string.setup_local_text, R.string.setup_local_action, Page.PROFILES)
    Step(R.string.setup_copy, R.string.setup_copy_text, R.string.setup_copy_action, Page.BACKUP)
    Step(R.string.setup_review, R.string.setup_review_text, R.string.setup_review_action, Page.HISTORY)
}

@Composable
private fun Privacy() {
    Heading(R.string.privacy_local)
    Detail(stringResource(R.string.privacy_local_text))
    Heading(R.string.privacy_export)
    Detail(stringResource(R.string.privacy_export_text))
    Heading(R.string.privacy_services)
    Detail(stringResource(R.string.privacy_services_text))
    Detail(stringResource(R.string.privacy_service_text))
}

internal fun timestamp(millis: Long): String = EpochMillis.display(millis)

@Composable
internal fun backupSummary(status: BackupStatus) = when {
    status.folder == null -> stringResource(R.string.backup_off)
    status.error != null -> stringResource(R.string.backup_error)
    status.lastSuccessAtMs == null -> stringResource(R.string.backup_needed)
    status.pending -> stringResource(R.string.backup_pending)
    else -> stringResource(R.string.backup_date, timestamp(requireNotNull(status.lastSuccessAtMs)))
}

@Composable
private fun History(width: Modifier, state: ScreenState, model: SettingsModel, scroll: LazyListState) {
    var search by rememberSaveable(state.historyQuery) { mutableStateOf(state.historyQuery) }
    val focus = LocalFocusManager.current
    fun submit() {
        focus.clearFocus()
        model.history(true, search.trim())
    }
    LaunchedEffect(state.busy, state.loadedHistory) {
        if (!state.busy && !state.loadedHistory && state.message == null) model.history(true)
    }
    Column(width) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = search, onValueChange = { if (it.length <= 512) search = it },
                modifier = Modifier.weight(1f), singleLine = true,
                label = { Text(stringResource(R.string.search_history)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
            TextButton(::submit, enabled = !state.busy) { Text(stringResource(R.string.search)) }
        }
        LazyColumn(Modifier.fillMaxWidth(), state = scroll, contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (state.history.isEmpty() && !state.busy) item {
                Detail(stringResource(if (state.historyQuery.isBlank()) R.string.history_empty else R.string.no_matches))
            }
            items(state.history, key = { it.id }) {
                Column {
                    Detail(timestamp(it.timestampMs))
                    Text(it.description, style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (state.moreHistory && state.history.isNotEmpty()) item {
                Action(R.string.more, !state.busy) { model.history(false) }
            }
        }
    }
}
