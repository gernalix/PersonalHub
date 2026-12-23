package com.gernalix.luoghi.hub

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompleteRepository
import com.gernalix.luoghi.capsules.addressautocomplete.PlaceCatalogUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlacesCatalogSettings() {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val prefs = remember(app) { PlaceCatalogUpdates.preferences(app) }
    var updates by remember(app) { mutableStateOf(PlaceCatalogUpdates.enabled(app)) }
    var google by remember(app) { mutableStateOf(prefs.getBoolean(AddressAutocompleteRepository.GOOGLE_ENABLED, false)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }

    LaunchedEffect(app) {
        if (updates) {
            try {
                withContext(Dispatchers.IO) { PlaceCatalogUpdates.restoreIfEnabled(app) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.public_catalog_settings), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth().testTag("places-catalog-updates")
            .toggleable(updates, enabled = !busy, role = Role.Checkbox) { next ->
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { PlaceCatalogUpdates.setEnabled(app, next) }
                        error = false
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = true }
                    finally {
                        updates = PlaceCatalogUpdates.enabled(app)
                        busy = false
                    }
                }
            }, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.public_refresh), Modifier.weight(1f))
            Checkbox(checked = updates, onCheckedChange = null, enabled = !busy)
        }
        Text(stringResource(R.string.public_refresh_hint), style = MaterialTheme.typography.bodySmall)
        if (error) Text(stringResource(R.string.public_settings_error), color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth().testTag("places-google-unmatched")
            .toggleable(google, role = Role.Checkbox) { next ->
                prefs.edit().putBoolean(AddressAutocompleteRepository.GOOGLE_ENABLED, next).apply()
                google = next
            }, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.public_google), Modifier.weight(1f))
            Checkbox(checked = google, onCheckedChange = null)
        }
        Text(stringResource(R.string.public_google_hint), style = MaterialTheme.typography.bodySmall)
    }
}
