package com.gernalix.personalhub.core.hubcontext

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubTagKinds
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One-field typed picker shared by feature modules for optional context facets and tags. */
@Composable
fun HubFacetPickerDialog(
    namespace: String,
    selected: List<HubEntitySummary>,
    onSelectedChange: (List<HubEntitySummary>) -> Unit,
    onDismiss: () -> Unit,
    allowedModules: Set<String> = emptySet(),
    allowTags: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var page by remember(query, namespace, allowedModules, allowTags) { mutableStateOf<HubFacetSearchPage?>(null) }

    val excludedRefs = selected.mapTo(mutableSetOf()) { it.ref }

    LaunchedEffect(query, namespace, allowedModules, allowTags, excludedRefs) {
        delay(150)
        page = try {
            HubContextRuntime.searchFacets(query, namespace, 50, allowedModules, allowTags, excludedRefs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HubFacetSearchPage(emptyList(), incomplete = true)
        }
    }

    HubInputAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Context") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    selected.forEach { summary ->
                        AssistChip(
                            onClick = { onSelectedChange(selected - summary) },
                            label = { Text("${summary.attributes["icon"] ?: pickerIcon(summary.ref)} ${summary.label} ×") },
                        )
                    }
                }
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Search people, places, substances, tags…") },
                    singleLine = true,
                )
                if (page?.incomplete == true) Text(stringResource(R.string.hub_search_incomplete))
                LazyColumn {
                    items(page?.results.orEmpty().filter { candidate -> selected.none { it.ref == candidate.summary.ref } }, key = { it.summary.ref.toString() }) { candidate ->
                        TextButton(
                            onClick = { onSelectedChange(selected + candidate.summary) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("${candidate.icon} ${candidate.summary.label} · ${candidate.typeLabel}") }
                    }
                    if (allowTags && query.startsWith("#") && query.removePrefix("#").isNotBlank()) {
                        item {
                            TextButton(onClick = {
                                scope.launch {
                                    val created = HubContextRuntime.tags().create(
                                        namespace,
                                        query.removePrefix("#"),
                                        kind = if (namespace == HubTagNamespaces.SOLDI_CATEGORY) HubTagKinds.CATEGORY else HubTagKinds.FREE,
                                    ).let { it.tag ?: it.exactDuplicate }
                                    if (created != null) {
                                        onSelectedChange(selected + HubEntitySummary(
                                            HubEntityRef("tags", "tag", created.id), created.name, created.namespace,
                                            attributes = mapOf("icon" to (created.icon ?: "🏷"), "namespace" to created.namespace),
                                        ))
                                        query = ""
                                    }
                                }
                            }) { Text("🏷 Create ${query.removePrefix("#").trim()}") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

private fun pickerIcon(ref: HubEntityRef) = when (ref.moduleId) {
    "people" -> "👤"
    "places" -> "📍"
    "substances" -> "💊"
    "tags" -> "🏷"
    else -> "•"
}

@Composable
fun HubFacetChips(
    values: List<HubEntitySummary>,
    modifier: Modifier = Modifier,
    maxVisible: Int = 3,
    onSelect: ((HubEntitySummary) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val visible = values.take(maxVisible.coerceAtLeast(0))
    FlowRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        visible.forEach { summary ->
            AssistChip(onClick = { if (onSelect != null) onSelect(summary) else onClick?.invoke() }, label = { Text(listOf(summary.attributes["icon"] ?: pickerIcon(summary.ref), summary.label).filter(String::isNotBlank).joinToString(" ")) })
        }
        val overflow = values.size - visible.size
        if (overflow > 0) AssistChip(onClick = { onClick?.invoke() }, label = { Text("+$overflow") })
    }
}
