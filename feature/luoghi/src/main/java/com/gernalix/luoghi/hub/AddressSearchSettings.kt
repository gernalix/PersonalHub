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

@Composable
internal fun AddressSearchSettings() {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { app.getSharedPreferences("places_geocoding", android.content.Context.MODE_PRIVATE) }
    var google by remember(app) { mutableStateOf(prefs.getBoolean(AddressAutocompleteRepository.GOOGLE_ENABLED, false)) }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().testTag("places-google-unmatched")
            .toggleable(google, role = Role.Checkbox) { next ->
                prefs.edit().putBoolean(AddressAutocompleteRepository.GOOGLE_ENABLED, next).apply()
                google = next
            }, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.address_google), Modifier.weight(1f))
            Checkbox(checked = google, onCheckedChange = null)
        }
        Text(stringResource(R.string.address_google_hint), style = MaterialTheme.typography.bodySmall)
    }
}
