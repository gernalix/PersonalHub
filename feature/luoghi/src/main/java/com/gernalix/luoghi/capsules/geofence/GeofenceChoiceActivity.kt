package com.gernalix.luoghi.capsules.geofence

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.LuoghiHomeContent
import com.gernalix.luoghi.PlaceFormState
import com.gernalix.luoghi.PlaceLocationSource
import com.gernalix.luoghi.R
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.ui.place.AddressResultsCredit
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource
import com.gernalix.luoghi.ui.theme.LuoghiTheme
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.ModuleHistoryHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Not exported. Only a private, immutable notification can open this captured visit. */
class GeofenceChoiceActivity : ComponentActivity() {
    private var owner: String? = null

    override fun onResume() {
        super.onResume()
        if (owner != null && owner != DatabaseProfiles.activeProfileId(this)) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PLAY_DISTRIBUTION || DatabaseStartupGate.blockIfNotReady(this)) {
            finish()
            return
        }
        val choice = GeofenceChoice.read(intent)
        if (choice == null || choice.profile != DatabaseProfiles.activeProfileId(this)) {
            finish()
            return
        }
        owner = choice.profile
        setContent {
            LuoghiTheme {
                var adding by rememberSaveable { mutableStateOf(false) }
                if (adding) {
                    val draft = choice.sample?.let {
                        PlaceFormState(lat = it.latitude, lon = it.longitude, locationSource = PlaceLocationSource.CURRENT_LOCATION)
                    } ?: PlaceFormState()
                    Surface(Modifier.fillMaxSize()) {
                        ModuleHistoryHost("places", choice.rowId) {
                            LuoghiHomeContent(initialNewPlace = draft, visit = choice,
                                onVisitSaved = ::finish, onVisitCancelled = { adding = false })
                        }
                    }
                } else {
                    VisitChoiceDialog(choice, onClose = ::finish, onAdd = { adding = true })
                }
            }
        }
    }
}

@Composable
private fun VisitChoiceDialog(choice: GeofenceChoice, onClose: () -> Unit, onAdd: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<PlaceEntity>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(choice) {
        try {
            rows = withContext(Dispatchers.IO) { choice.candidates(context, System.currentTimeMillis()) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true; rows = emptyList() }
    }
    fun decide(id: String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { choice.choose(context, id, System.currentTimeMillis()) }
                when (result) {
                    GeofenceChoice.Result.STALE -> { rows = emptyList(); failed = false }
                    GeofenceChoice.Result.CHOSEN, GeofenceChoice.Result.NONE -> onClose()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    val candidates = rows
    HubInputAlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.geofence_choose_title)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (failed) Text(stringResource(R.string.geofence_choose_error), color = MaterialTheme.colorScheme.error)
                when {
                    candidates == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    candidates.isEmpty() -> if (!failed) Text(stringResource(R.string.geofence_choose_stale))
                    else -> {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("geofence-candidates")) {
                            items(candidates, key = { it.uuid }) { place ->
                                ListItem(
                                    headlineContent = { Text(place.nickname.ifBlank { stringResource(R.string.unnamed_place) }) },
                                    supportingContent = {
                                        val lat = place.lat
                                        val lon = place.lon
                                        val details = place.address?.takeIf { it.isNotBlank() }
                                            ?: if (lat != null && lon != null) stringResource(R.string.public_coords, lat, lon) else ""
                                        Text(details)
                                    },
                                    modifier = Modifier.testTag("candidate-${place.uuid}")
                                        .clickable(enabled = !busy) { decide(place.uuid) },
                                )
                                HorizontalDivider()
                            }
                            if (candidates.any { it.uuid.startsWith("osm:") }) {
                                item { AddressResultsCredit(AddressSuggestionSource.PublicPlace) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!candidates.isNullOrEmpty()) {
                TextButton(enabled = !busy, onClick = onAdd) {
                    Text(stringResource(R.string.geofence_choose_new))
                }
            } else TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        },
        dismissButton = {
            if (!candidates.isNullOrEmpty()) TextButton(enabled = !busy, onClick = { decide(null) }) {
                Text(stringResource(R.string.geofence_choose_none))
            }
        },
    )
}
