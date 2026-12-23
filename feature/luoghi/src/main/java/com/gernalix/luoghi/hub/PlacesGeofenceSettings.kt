package com.gernalix.luoghi.hub

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceNotifier
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.luoghi.capsules.geofence.GeofenceRegistrationHealth
import com.gernalix.luoghi.capsules.geofence.GeofenceHealthState
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.google.android.gms.location.GeofenceStatusCodes
import android.net.Uri
import java.text.DateFormat
import java.util.Date
import com.gernalix.luoghi.capsules.geofence.GeofencePreferences
import com.gernalix.luoghi.capsules.geofence.GeofenceLearning
import com.gernalix.luoghi.data.DatabaseMutationCoordinator
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import com.gernalix.luoghi.capsules.geofence.ActiveDepartureService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PlacesGeofenceSettings() {
    PlacesCatalogSettings()
    if (BuildConfig.PLAY_DISTRIBUTION) return
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { GeofencePreferences(context) }
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var minutes by remember { mutableIntStateOf(prefs.dwellMinutes) }
    var expanded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    fun save(on: Boolean, delay: Int) {
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { prefs.update(on, delay) }
                enabled = on
                minutes = delay
            } finally {
                saving = false
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.geofence_global_switch), Modifier.weight(1f))
        Switch(checked = enabled, enabled = !saving, onCheckedChange = { save(it, minutes) })
    }
    if (enabled) {
        var automatic by remember { mutableStateOf(prefs.automaticVisits) }
        var noticeMinutes by remember { mutableIntStateOf(prefs.notificationMinutes) }
        var noticeExpanded by remember { mutableStateOf(false) }
        var optionError by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.geofence_auto_visits), Modifier.weight(1f))
            Switch(checked = automatic, enabled = !saving, onCheckedChange = { on ->
                saving = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { prefs.setAutomaticVisits(on) }
                        automatic = prefs.automaticVisits
                        optionError = false
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { optionError = true }
                    finally { saving = false }
                }
            })
        }
        Text(stringResource(R.string.geofence_auto_visits_help), style = MaterialTheme.typography.bodySmall)
        if (optionError) Text(stringResource(R.string.geofence_learning_error), color = MaterialTheme.colorScheme.error)
        if (automatic) {
            var recognize by remember { mutableStateOf(prefs.recognizePublicPlaces) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.public_geo), Modifier.weight(1f))
                Checkbox(checked = recognize, enabled = !saving, onCheckedChange = { on ->
                    saving = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { prefs.setRecognizePublicPlaces(on) }
                            recognize = prefs.recognizePublicPlaces
                            optionError = false
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { optionError = true }
                        finally { saving = false }
                    }
                })
            }
            Text(stringResource(R.string.public_geo_hint), style = MaterialTheme.typography.bodySmall)
            androidx.compose.foundation.layout.Box {
                OutlinedButton(onClick = { noticeExpanded = true }) {
                    Text(stringResource(R.string.geofence_visit_notification_minutes, noticeMinutes))
                }
                DropdownMenu(expanded = noticeExpanded, onDismissRequest = { noticeExpanded = false }) {
                    for (choice in listOf(1, 5, 10, 15, 30, 60, 120)) {
                        DropdownMenuItem(text = { Text("$choice min") }, onClick = {
                            noticeExpanded = false
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { prefs.setNotificationMinutes(choice) }
                                    noticeMinutes = choice
                                    optionError = false
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { optionError = true }
                            }
                        })
                    }
                }
            }
        }
        LearnedGeofenceZones()
        val quickFlow = remember(prefs) { prefs.observeQuickDeparture() }
        val quickDeparture by quickFlow.collectAsState(initial = prefs.quickDepartureEnabled)
        val quickRunning by ActiveDepartureService.running.collectAsState()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.departure_quick_switch), Modifier.weight(1f))
            Switch(checked = quickDeparture, onCheckedChange = { on ->
                scope.launch { withContext(Dispatchers.IO) { prefs.setQuickDeparture(on) } }
            })
        }
        if (quickDeparture) Text(stringResource(if (quickRunning) R.string.departure_running else R.string.departure_help),
            style = MaterialTheme.typography.bodySmall)
        val profile = DatabaseProfiles.activeProfileId(context)
        val store = remember(context) { GeofenceRegistrationHealth(context) }
        val healthFlow = remember(store, profile) { store.observe(profile) }
        val health by healthFlow.collectAsState(initial = store.read(profile))
        val registration = health
        val locationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true)
        }
        when (registration?.state) {
            GeofenceHealthState.REGISTERED, GeofenceHealthState.LIMITED, GeofenceHealthState.WAITING_FOR_LOCATION -> {
                val count = registration.monitored
                val eligible = registration.eligible
                if (count != null && eligible != null) Text(stringResource(R.string.geofence_last_registration_counts, count, eligible))
                if (registration.state == GeofenceHealthState.WAITING_FOR_LOCATION) Text(stringResource(R.string.geofence_waiting_for_location))
                else if (registration.state == GeofenceHealthState.LIMITED) Text(stringResource(R.string.geofence_capacity))
            }
            GeofenceHealthState.PERMISSION_MISSING -> {
                Text(stringResource(R.string.geofence_permission_guidance), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = {
                    locationSettings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }) { Text(stringResource(R.string.geofence_open_app_settings)) }
            }
            GeofenceHealthState.FAILED -> {
                Text(stringResource(R.string.geofence_health_failed), color = MaterialTheme.colorScheme.error)
                registration.errorCode?.let { Text(stringResource(R.string.geofence_platform_error, it)) }
                if (registration.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) Text(stringResource(R.string.geofence_health_accuracy))
                TextButton(onClick = { locationSettings.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) {
                    Text(stringResource(R.string.geofence_open_location_settings))
                }
            }
            else -> Text(stringResource(R.string.geofence_health_unknown))
        }
        registration?.let {
            Text(stringResource(R.string.geofence_health_checked_at, DateFormat.getDateTimeInstance().format(Date(it.checkedAt))),
                style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = { PlaceGeofenceReceiver.requestRestore(context, refreshAnchor = true) }) {
            Text(stringResource(R.string.geofence_retry_registration))
        }
        var notificationsAvailable by remember { mutableStateOf(PlaceGeofenceNotifier.available(context)) }
        val notificationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            notificationsAvailable = PlaceGeofenceNotifier.available(context)
        }
        if (!notificationsAvailable) {
            TextButton(onClick = {
                notificationSettings.launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text(stringResource(R.string.geofence_android_notifications)) }
        }
        androidx.compose.foundation.layout.Box {
            OutlinedButton(enabled = !saving, onClick = { expanded = true }) {
                Text(stringResource(R.string.geofence_dwell_minutes, minutes))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (choice in listOf(1, 3, 5, 10, 15, 30, 60)) {
                    DropdownMenuItem(text = { Text("$choice min") }, onClick = {
                        expanded = false
                        save(enabled, choice)
                    })
                }
            }
        }
    }
}

private data class LearnedZoneRow(val zone: GeofenceLearning.Zone, val name: String)

/** Explicit user control over learned rules; all writes use the existing Places owner lock. */
@Composable
private fun LearnedGeofenceZones() {
    val context = LocalContext.current.applicationContext
    val profile = DatabaseProfiles.activeProfileId(context)
    val scope = rememberCoroutineScope()
    var expanded by remember(profile) { mutableStateOf(false) }
    var revision by remember(profile) { mutableIntStateOf(0) }
    var rows by remember(profile) { mutableStateOf<List<LearnedZoneRow>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var shown by remember(profile) { mutableIntStateOf(20) }
    var forget by remember { mutableStateOf<LearnedZoneRow?>(null) }
    suspend fun <T> access(block: suspend (PersonalHubDatabase, GeofenceLearning) -> T): T = withContext(Dispatchers.IO) {
        DatabaseMutationCoordinator.mutex.withLock {
            check(DatabaseProfiles.activeProfileId(context) == profile && DatabaseStartupGate.status(context).ready)
            val db = PersonalHubDatabase.get(context)
            db.withTransaction { block(db, GeofenceLearning(db)) }
        }
    }
    fun change(zone: GeofenceLearning.Zone, radius: Int?) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                check(access { _, learning -> learning.updateZone(zone.id, radius) })
                failed = false
                revision++
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { loading = false }
        }
    }
    TextButton(onClick = { expanded = !expanded; if (expanded) revision++ }) {
        Text(stringResource(R.string.geofence_learned_zones))
    }
    LaunchedEffect(profile, expanded, revision) {
        if (!expanded) return@LaunchedEffect
        loading = true
        try {
            rows = access { db, learning ->
                learning.zones().sortedByDescending { it.lastCancelledAt }.mapNotNull { zone ->
                    db.placeDao().getPlace(zone.placeId)?.let { place -> LearnedZoneRow(zone, place.nickname) }
                }
            }
            failed = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    if (expanded) {
        Text(stringResource(R.string.geofence_learned_zones_help), style = MaterialTheme.typography.bodySmall)
        if (loading) Text(stringResource(R.string.geofence_learning_loading))
        if (failed) Text(stringResource(R.string.geofence_learning_error), color = MaterialTheme.colorScheme.error)
        if (!loading && !failed && rows.isEmpty()) Text(stringResource(R.string.geofence_learning_empty))
        for (row in rows.take(shown)) key(row.zone.id) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.name.ifBlank { stringResource(R.string.unnamed_place) }, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(if (row.zone.cancellations >= GeofenceLearning.REJECTION_LIMIT)
                        R.string.geofence_learning_excluded else R.string.geofence_learning_pending, row.zone.cancellations))
                    Text(String.format(java.util.Locale.ROOT, "%.5f, %.5f", row.zone.latitude, row.zone.longitude),
                        style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = !loading && row.zone.radiusM > 10, onClick = { change(row.zone, (row.zone.radiusM - 5).coerceAtLeast(10)) }) { Text("−") }
                        Text(stringResource(R.string.geofence_learning_radius, row.zone.radiusM))
                        TextButton(enabled = !loading && row.zone.radiusM < 50, onClick = { change(row.zone, (row.zone.radiusM + 5).coerceAtMost(50)) }) { Text("+") }
                    }
                    TextButton(enabled = !loading, onClick = { forget = row }) { Text(stringResource(R.string.geofence_learning_allow_again)) }
                }
            }
        }
        if (shown < rows.size) TextButton(onClick = { shown += 20 }) { Text(stringResource(R.string.geofence_learning_more)) }
    }
    forget?.let { row ->
        AlertDialog(onDismissRequest = { forget = null },
            title = { Text(stringResource(R.string.geofence_learning_allow_again)) },
            text = { Text(stringResource(R.string.geofence_learning_forget_confirm, row.name)) },
            confirmButton = { TextButton(onClick = { forget = null; change(row.zone, null) }) { Text(stringResource(R.string.geofence_learning_allow_again)) } },
            dismissButton = { TextButton(onClick = { forget = null }) { Text(stringResource(R.string.geofence_learning_cancel)) } })
    }
}
