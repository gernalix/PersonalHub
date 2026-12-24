package com.example.multitimetracker

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.safeDrawingPadding
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.multitimetracker.capsules.alerts.state.AlertsUiState
import com.example.multitimetracker.capsules.alerts.ui.AlertsPane
import com.example.multitimetracker.capsules.now.state.NowUiState
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.example.multitimetracker.perf.StartupPerfTrace
import com.example.multitimetracker.persistence.SnapshotSqlite
import com.example.multitimetracker.ui.AppRoot
import com.example.multitimetracker.ui.theme.MultiTimeTrackerTheme
import com.example.multitimetracker.widget.QuickEventWidgetDeepLink
import com.example.multitimetracker.widget.QuickEventWidgetProvider
import com.example.multitimetracker.widget.QuickSessionWidgetProvider
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var hubRequest by mutableStateOf<String?>(null)
    private var hubSessionId by mutableStateOf<Long?>(null)
    private var hubChainId by mutableStateOf<Long?>(null)
    private var hubQuickEventEntryId by mutableStateOf<Long?>(null)
    private var pendingQuickEventTarget by mutableStateOf<QuickEventTarget?>(null)
    private var alertRequest by mutableStateOf<UnifiedAlertsRoute.Request?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupPerfTrace.activityOnCreateStart()
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        updateIntentState(intent)
        enableEdgeToEdge()
        setContent {
            MultiTimeTrackerTheme {
                com.gernalix.personalhub.core.ui.ModuleHistoryHost("timer", "$hubSessionId:$hubChainId:$hubQuickEventEntryId:$pendingQuickEventTarget:$hubRequest") {
                MultiTimeTrackerApp(
                    hubSessionId = hubSessionId,
                    onHubSessionDismiss = { hubSessionId = null },
                    hubChainId = hubChainId,
                    onHubChainDismiss = { hubChainId = null },
                    hubQuickEventEntryId = hubQuickEventEntryId,
                    onHubQuickEventEntryDismiss = { hubQuickEventEntryId = null },
                    pendingQuickEventTarget = pendingQuickEventTarget,
                    onPendingQuickEventTargetConsumed = { pendingQuickEventTarget = null },
                    alertRequest = alertRequest,
                    onIntegrityExit = { returnToHubHome() },
                )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateIntentState(intent)
    }

    private fun updateIntentState(intent: Intent?) {
        hubRequest = intent?.dataString
        hubSessionId = intent.hubSessionId(this)
        hubChainId = intent?.data?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/timer" }
            ?.getQueryParameter("chainId")?.toLongOrNull()?.takeIf { it > 0 }
        hubQuickEventEntryId = intent.hubQuickEventEntryId(this)
        pendingQuickEventTarget = QuickEventWidgetDeepLink.requestFrom(intent)
        alertRequest = UnifiedAlertsRoute.parse(intent)
    }
}

class AlertsActivity : ComponentActivity() {
    private var request by mutableStateOf<UnifiedAlertsRoute.Request?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        request = UnifiedAlertsRoute.parse(intent)
        enableEdgeToEdge()
        setContent {
            MultiTimeTrackerTheme {
                MultiTimeTrackerApp(alertRequest = request, onCloseAlerts = ::finish, onIntegrityExit = { returnToHubHome() })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        request = UnifiedAlertsRoute.parse(intent)
    }
}

private fun ComponentActivity.returnToHubHome() {
    packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }
    finish()
}

private fun Intent?.hubSessionId(context: android.content.Context): Long? = this?.data
    ?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/timer" }
    ?.getQueryParameter("sessionId")?.let { id ->
        id.toLongOrNull() ?: com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule(context).localKey("timer/session", id)?.toLongOrNull()
    }

private fun Intent?.hubQuickEventEntryId(context: android.content.Context): Long? = this?.data
    ?.takeIf { it.scheme == "personalhub" && it.host == "module" && it.path == "/timer" }
    ?.getQueryParameter("quickEventEntryId")?.let { id ->
        id.toLongOrNull() ?: com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule(context).localKey("timer/quick_event_entry", id)?.toLongOrNull()
    }

@Composable
private fun MultiTimeTrackerApp(
    onIntegrityExit: () -> Unit,
    hubSessionId: Long? = null,
    onHubSessionDismiss: () -> Unit = {},
    hubChainId: Long? = null,
    onHubChainDismiss: () -> Unit = {},
    hubQuickEventEntryId: Long? = null,
    onHubQuickEventEntryDismiss: () -> Unit = {},
    pendingQuickEventTarget: QuickEventTarget? = null,
    onPendingQuickEventTargetConsumed: () -> Unit = {},
    alertRequest: UnifiedAlertsRoute.Request? = null,
    onCloseAlerts: (() -> Unit)? = null,
    vm: MainViewModel = viewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val alertsState by vm.alertsCapsule.uiState.collectAsState()
    val nowState by vm.nowCapsule.uiState.collectAsState()
    val integrityBlock by vm.integrityBlock.collectAsState()
    val notificationPermissionGranted = remember { mutableStateOf(hasNotificationPermission(context)) }
    val showNotificationPermissionRationale = remember { mutableStateOf(false) }
    val exactAlarmAllowed = remember { mutableStateOf(TimeFenceTimerScheduler.canScheduleExactAlarms(context)) }
    val exactAlarmPromptDismissed = remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    vm.onAppForeground(context)
                    notificationPermissionGranted.value = hasNotificationPermission(context)
                    exactAlarmAllowed.value = TimeFenceTimerScheduler.canScheduleExactAlarms(context)
                }
                Lifecycle.Event.ON_PAUSE -> vm.onAppBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationPermissionGranted.value = it
    }

    LaunchedEffect(Unit) {
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            SnapshotSqlite.ensureStartupSessionSchema(app)
            val fastHomeApplied = vm.loadStartupHomeFromSessionTables(app)
            vm.initialize(app, fastHomeAlreadyApplied = fastHomeApplied)
            SnapshotSqlite.ensureStartupQuickEventSchema(app)
        }
        StartupPerfTrace.firstFrame()
        withContext(Dispatchers.Main.immediate) {
            android.view.Choreographer.getInstance().postFrameCallback {
                android.view.Choreographer.getInstance().postFrameCallback {
                    com.example.multitimetracker.api.TimerStartupApi.signalFirstUsableScreen()
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && !notificationPermissionGranted.value) {
            showNotificationPermissionRationale.value = true
        }
    }

    val latestVm = rememberUpdatedState(vm)
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == com.example.multitimetracker.hub.TimerHistoryUndo.ACTION_SESSIONS_CHANGED) {
                    if (i.getBooleanExtra(com.example.multitimetracker.hub.TimerHistoryUndo.EXTRA_TRANSITION_UNDONE, false))
                        latestVm.value.refreshAfterSessionTransitionUndo(context)
                    else latestVm.value.refreshAfterHistoryUndo(context)
                } else if (i.action == QuickEventWidgetProvider.ACTION_EVENTS_CHANGED) {
                    // Widgets commit directly to the event tables. A session snapshot can
                    // predate the tap or be absent altogether on an events-only profile.
                    latestVm.value.quickEventsCapsule.refreshScreenSnapshot(context)
                } else if (i.action == QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED) {
                    latestVm.value.reloadFromSnapshot(context)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(QuickSessionWidgetProvider.ACTION_SNAPSHOT_CHANGED).apply {
                addAction(QuickEventWidgetProvider.ACTION_EVENTS_CHANGED)
                addAction(com.example.multitimetracker.hub.TimerHistoryUndo.ACTION_SESSIONS_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    if (integrityBlock?.ok == false) {
        AlertDialog(
            onDismissRequest = onIntegrityExit,
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(integrityBlock?.blockingTitle ?: stringResource(R.string.integrity_gate_title)) },
            text = { Text(integrityBlock?.blockingBody ?: stringResource(R.string.integrity_gate_body)) },
            confirmButton = {
                TextButton(onClick = onIntegrityExit) {
                    Text(stringResource(R.string.integrity_gate_return_home))
                }
            },
        )
        return
    }

    val exactAlarmRequired = requiresExactAlarmPermission(nowState, alertsState)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && exactAlarmRequired && !exactAlarmAllowed.value && !exactAlarmPromptDismissed.value) {
        AlertDialog(
            onDismissRequest = { exactAlarmPromptDismissed.value = true },
            title = { Text(stringResource(R.string.exact_alarm_permission_title)) },
            text = { Text(stringResource(R.string.exact_alarm_permission_body)) },
            confirmButton = {
                TextButton(onClick = { TimeFenceTimerScheduler.openExactAlarmSettings(context) }) {
                    Text(stringResource(R.string.timed_tag_alarm_permission_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { exactAlarmPromptDismissed.value = true }) {
                    Text(stringResource(R.string.annulla))
                }
            },
        )
    }

    if (Build.VERSION.SDK_INT >= 33 && !notificationPermissionGranted.value && showNotificationPermissionRationale.value) {
        AlertDialog(
            onDismissRequest = { showNotificationPermissionRationale.value = false },
            title = { Text(stringResource(R.string.notification_permission_title)) },
            text = { Text(stringResource(R.string.notification_permission_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showNotificationPermissionRationale.value = false
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) { Text(stringResource(R.string.notification_permission_allow)) }
            },
            dismissButton = {
                TextButton(onClick = { showNotificationPermissionRationale.value = false }) {
                    Text(stringResource(R.string.notification_permission_not_now))
                }
            },
        )
    }

    if (onCloseAlerts != null) {
        AlertsPane(
            capsule = vm.alertsCapsule,
            state = alertsState,
            modifier = Modifier.safeDrawingPadding().testTag("unified-alert-center"),
            initialFilter = alertRequest?.filter ?: UnifiedAlertsRoute.Filter.ALL,
            initialPlaceId = alertRequest?.placeId,
            onNavigateUp = onCloseAlerts,
        )
        return
    }

    AppRoot(
        vm = vm,
        hubSessionId = hubSessionId,
        onHubSessionDismiss = onHubSessionDismiss,
        hubChainId = hubChainId,
        onHubChainDismiss = onHubChainDismiss,
        pendingQuickEventTarget = pendingQuickEventTarget,
        onPendingQuickEventTargetConsumed = onPendingQuickEventTargetConsumed,
        alertRequest = alertRequest,
        hubQuickEventEntryId = hubQuickEventEntryId,
        onHubQuickEventEntryDismiss = onHubQuickEventEntryDismiss,
    )
}

private fun requiresExactAlarmPermission(nowState: NowUiState, alertsState: AlertsUiState): Boolean {
    val timed = nowState.runningSessions.any { session ->
        val end = session.expectedEndMs
        session.endMs == null && end != null && end > nowState.nowMs &&
            TimedSessionSupport.findTimedTagMatchForSession(session, nowState.tags)?.notificationType?.let {
                it != com.example.multitimetracker.model.TimedTagNotificationType.NONE
            } == true
    }
    return timed || alertsState.timeFenceRules.any { it.isEnabled && !it.isDeleted }
}

private fun hasNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
