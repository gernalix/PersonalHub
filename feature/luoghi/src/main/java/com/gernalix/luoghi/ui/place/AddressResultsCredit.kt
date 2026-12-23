package com.gernalix.luoghi.ui.place

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource

@Composable
internal fun AddressResultsCredit(source: AddressSuggestionSource) {
    when (source) {
        AddressSuggestionSource.Copenhagen -> {
            val credit = stringResource(R.string.address_dar_credit)
            Text(remember(credit) { AnnotatedString.fromHtml(credit) },
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AddressSuggestionSource.AndroidGeocoder ->
            Text(stringResource(R.string.address_suggestions_android), style = MaterialTheme.typography.bodySmall)
        else -> Unit
    }
}
