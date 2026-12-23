// Synthetic design study. Only copy to a temporary debug source set for offline rendering.
package com.gernalix.personalhub.designstudy

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.HubSearchField
import com.gernalix.personalhub.core.ui.HubTheme

@Preview(name = "Places - visit first", widthDp = 390, heightDp = 680)
@Composable
private fun VisitFirst() = PlacesStudy(visitFirst = true)

@Preview(name = "Places - search first", widthDp = 390, heightDp = 680)
@Composable
private fun SearchFirst() = PlacesStudy(visitFirst = false)

@Composable
private fun PlacesStudy(visitFirst: Boolean) {
    HubTheme(darkTheme = false) {
        val colors = MaterialTheme.colorScheme
        val type = MaterialTheme.typography
        val places = listOf("Glasshouse" to "Here now", "Harbour library" to "Yesterday", "Pine studio" to "8 Dec")
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Places", Modifier.weight(1f), style = type.headlineMedium, fontWeight = FontWeight.SemiBold)
                FilledTonalIconButton(onClick = {}) { Icon(Icons.Outlined.Add, "New place") }
                IconButton(onClick = {}) { Icon(Icons.Outlined.MoreVert, "Options") }
            }
            if (!visitFirst) Search()
            Surface(color = colors.primaryContainer, shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Checked in since 09:15", style = type.labelLarge)
                            Text("Glasshouse", style = if (visitFirst) type.headlineSmall else type.titleMedium)
                        }
                        if (!visitFirst) Button(onClick = {}) { Text("Check out") }
                    }
                    if (visitFirst) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = {}) { Text("Manual check-in") }
                        Button(onClick = {}) { Text("Check out") }
                    }
                }
            }
            if (visitFirst) Search()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("3 places", style = type.titleMedium)
                if (!visitFirst) TextButton(onClick = {}) { Text("Manual check-in") }
                TextButton(onClick = {}) { Text("Visits") }
            }
            Surface(color = colors.surfaceContainerLowest, shape = MaterialTheme.shapes.medium) {
                Column {
                    places.forEachIndexed { index, (place, lastVisit) ->
                        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                        ListItem(
                            leadingContent = { Icon(Icons.Outlined.LocationOn, null, tint = colors.primary) },
                            supportingContent = { Text(lastVisit) },
                            trailingContent = { Icon(Icons.Outlined.MoreVert, "Place actions") },
                            colors = ListItemDefaults.colors(containerColor = colors.surfaceContainerLowest),
                        ) { Text(place) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Search() = HubSearchField(value = "", onValueChange = {}, placeholder = "Search places", showSearchIcon = true)
