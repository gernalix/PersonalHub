package com.gernalix.luoghi.ui.place

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.ADDRESS_FIELD_TAG
import com.gernalix.luoghi.ADDRESS_SUGGESTIONS_TAG
import com.gernalix.luoghi.AddressAutocompleteState
import com.gernalix.luoghi.AddressMessage
import com.gernalix.personalhub.core.ui.HubSearchField
import com.gernalix.luoghi.PlaceLocationSource
import com.gernalix.luoghi.PlaceFormState
import com.gernalix.luoghi.PlaceEditorTagStatus
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestion
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource
import androidx.compose.ui.platform.testTag
import com.gernalix.personalhub.core.ui.photo.rememberHubPhotoPicker
import com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource
import com.gernalix.personalhub.core.ui.SinceWhenCreationControl

@Composable
fun PlaceEditorDialog(
    form: PlaceFormState,
    addressState: AddressAutocompleteState,
    onAddressChange: (String) -> Unit,
    onAddressSuggestion: (AddressSuggestion) -> Unit,
    onNicknameChange: (String) -> Unit,
    onRadiusChange: (String) -> Unit,
    onNotesChange: (String) -> Unit,
    onPhotoChange: (String) -> Unit = {},
    onSave: (createSinceWhen: Boolean, selectedSourceId: String?) -> Unit,
    onDismiss: () -> Unit,
    onTagsChange: (String) -> Unit = {},
    onUseCurrentLocation: () -> Unit = {},
    onUseAddressLocation: () -> Unit = {},
    saving: Boolean = false,
    @androidx.annotation.StringRes saveError: Int? = null,
    onSavePlaceOnly: ((createSinceWhen: Boolean, selectedSourceId: String?) -> Unit)? = null,
    visitDetectedAt: Long? = null,
) {
    val pickPhoto = rememberHubPhotoPicker { onPhotoChange(it.reference) }
    val addedAt = remember(form.uuid) { System.currentTimeMillis() }
    var createSinceWhen by rememberSaveable(form.uuid) { mutableStateOf(false) }
    val canSave = !saving && form.canSave(addressState)
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("place-editor"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(if (form.uuid == null) stringResource(R.string.new_place) else stringResource(R.string.edit_place))
                if (saveError != null) {
                    Text(
                        stringResource(saveError),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState()),
            ) {
                if (visitDetectedAt != null) {
                    val time = android.text.format.DateFormat.getTimeFormat(androidx.compose.ui.platform.LocalContext.current)
                        .format(java.util.Date(visitDetectedAt))
                    Text(stringResource(R.string.geofence_new_visit_at, time), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (onSavePlaceOnly != null) {
                    TextButton(enabled = canSave, onClick = { onSavePlaceOnly(createSinceWhen, "added_at") }) {
                        Text(stringResource(R.string.place_save_without_checkin))
                    }
                }
                if (form.uuid == null) {
                    TextButton(onClick = onUseCurrentLocation, enabled = !saving && !addressState.loading) {
                        Text(stringResource(R.string.place_use_current_location))
                    }
                    TextButton(onClick = onUseAddressLocation, enabled = !saving && !addressState.loading) {
                        Text(stringResource(R.string.place_use_address_location))
                    }
                }
                Text(stringResource(when (form.locationSource) {
                    PlaceLocationSource.SAVED -> R.string.place_saved_location_preserved
                    PlaceLocationSource.CURRENT_LOCATION -> R.string.place_current_location_selected
                    PlaceLocationSource.ADDRESS -> R.string.place_address_location_help
                }), style = MaterialTheme.typography.bodySmall)
                PlaceEditor(
                    form = form,
                    addressState = addressState,
                    enabled = !saving,
                    onAddressChange = onAddressChange,
                    onAddressSuggestion = onAddressSuggestion,
                    onNicknameChange = onNicknameChange,
                    onRadiusChange = onRadiusChange,
                    onNotesChange = onNotesChange,
                    onPickPhoto = pickPhoto,
                    onRemovePhoto = { onPhotoChange("") },
                    onTagsChange = onTagsChange,
                )
                if (form.uuid == null) {
                    SinceWhenCreationControl(
                        timestampSources = listOf(SinceWhenTimestampSource(
                            "added_at",
                            stringResource(R.string.since_when_added_to_ph),
                            addedAt,
                            true,
                        )),
                        enabled = createSinceWhen,
                        selectedSourceId = "added_at",
                        saving = saving,
                        onEnabledChange = { createSinceWhen = it },
                        onSourceSelected = {},
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canSave, onClick = {
                onSave(createSinceWhen, "added_at")
            }) {
                Text(stringResource(if (visitDetectedAt == null) R.string.save else R.string.geofence_save_and_check_in))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun PlaceEditor(
    form: PlaceFormState,
    addressState: AddressAutocompleteState,
    enabled: Boolean,
    onAddressChange: (String) -> Unit,
    onAddressSuggestion: (AddressSuggestion) -> Unit,
    onNicknameChange: (String) -> Unit,
    onRadiusChange: (String) -> Unit,
    onNotesChange: (String) -> Unit,
    onPickPhoto: () -> Unit,
    onRemovePhoto: () -> Unit,
    onTagsChange: (String) -> Unit = {},
) {
    Column {
        HubSearchField(
            value = form.nickname,
            onValueChange = onNicknameChange,
            label = stringResource(R.string.nickname),
            enabled = enabled,
            singleLine = false,
            modifier = Modifier.fillMaxWidth(),
        )
        AddressField(
            form = form,
            addressState = addressState,
            onAddressChange = onAddressChange,
            onAddressSuggestion = onAddressSuggestion,
            enabled = enabled,
        )
        HubSearchField(
            value = form.radiusM,
            onValueChange = onRadiusChange,
            label = stringResource(R.string.radius_m),
            enabled = enabled,
            singleLine = false,
            modifier = Modifier.fillMaxWidth(),
        )
        if (form.radiusSuggested) {
            Text(stringResource(R.string.place_radius_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HubSearchField(
            value = form.notes,
            onValueChange = onNotesChange,
            label = stringResource(R.string.notes),
            enabled = enabled,
            singleLine = false,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(onClick = onPickPhoto, enabled = enabled) {
            Text(stringResource(if (form.photoUri.isBlank()) R.string.place_photo_add else R.string.place_photo_replace))
        }
        if (form.photoUri.isNotBlank()) {
            TextButton(onClick = onRemovePhoto, enabled = enabled) { Text(stringResource(R.string.place_photo_remove)) }
        }
        HubSearchField(
            value = form.tagsText,
            onValueChange = onTagsChange,
            label = stringResource(R.string.place_tags),
            enabled = enabled && form.tagStatus == PlaceEditorTagStatus.Ready,
            singleLine = false,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(stringResource(when (form.tagStatus) {
            PlaceEditorTagStatus.Loading -> R.string.place_tags_loading
            PlaceEditorTagStatus.Unavailable -> R.string.place_tags_unavailable
            PlaceEditorTagStatus.Ready -> R.string.place_tags_hint
        }), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun AddressField(
    form: PlaceFormState,
    addressState: AddressAutocompleteState,
    onAddressChange: (String) -> Unit,
    onAddressSuggestion: (AddressSuggestion) -> Unit,
    enabled: Boolean = true,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HubSearchField(
            value = form.address,
            onValueChange = onAddressChange,
            label = stringResource(R.string.place_or_address),
            enabled = enabled && addressState.message != AddressMessage.LOCATION_LOADING,
            modifier = Modifier.fillMaxWidth().testTag(ADDRESS_FIELD_TAG),
        )
        when {
            addressState.message != null -> Text(addressMessageText(addressState.message), style = MaterialTheme.typography.bodySmall)
            addressState.loading || addressState.searching -> Text(stringResource(R.string.address_suggestions_loading), style = MaterialTheme.typography.bodySmall)
        }
        if (enabled && !addressState.loading && !addressState.searching) AddressSuggestionList(addressState.suggestions, onAddressSuggestion)
    }
}

@Composable
private fun addressMessageText(message: AddressMessage): String = when (message) {
    AddressMessage.CONFIG_MISSING -> stringResource(R.string.address_suggestions_config_missing)
    AddressMessage.SEARCH_TIMEOUT -> stringResource(R.string.address_suggestions_timeout)
    AddressMessage.SEARCH_FAILED -> stringResource(R.string.address_suggestions_failed)
    AddressMessage.NO_RESULTS -> stringResource(R.string.address_suggestions_empty)
    AddressMessage.RESOLUTION_TIMEOUT -> stringResource(R.string.address_resolution_timeout)
    AddressMessage.RESOLUTION_FAILED -> stringResource(R.string.address_resolution_failed)
    AddressMessage.LOCATION_LOADING -> stringResource(R.string.place_location_loading)
    AddressMessage.LOCATION_PERMISSION_MISSING -> stringResource(R.string.place_location_permission_missing)
    AddressMessage.LOCATION_UNAVAILABLE -> stringResource(R.string.place_location_unavailable)
}

@Composable
private fun AddressSuggestionList(
    suggestions: List<AddressSuggestion>,
    onAddressSuggestion: (AddressSuggestion) -> Unit,
) {
    if (suggestions.isEmpty()) return
    AddressResultsCredit(suggestions.first().source)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
            .testTag(ADDRESS_SUGGESTIONS_TAG),
    ) {
        suggestions.forEach { suggestion ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAddressSuggestion(suggestion) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(suggestion.primaryText, fontWeight = FontWeight.SemiBold)
                if (suggestion.secondaryText.isNotBlank()) Text(suggestion.secondaryText)
            }
        }
    }
}
