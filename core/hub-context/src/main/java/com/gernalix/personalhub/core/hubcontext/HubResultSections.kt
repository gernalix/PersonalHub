package com.gernalix.personalhub.core.hubcontext

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.res.stringResource
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.ui.HubResultCardHeader
import com.gernalix.personalhub.core.ui.HubResultCardRow

/** Scoped to one selected value. Refreshing records must not reopen a group the user closed. */
@Stable
class HubResultSections(val listState: LazyListState = LazyListState()) {
    private val collapsed = mutableStateMapOf<String, Boolean>()

    internal fun expanded(module: String) = module !in collapsed

    internal fun toggle(module: String, headerKey: String) {
        if (collapsed.remove(module) != null) return
        val header = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == headerKey }
        if (header != null && header.index < listState.firstVisibleItemIndex) {
            // When a pinned group disappears, keep its header in view rather than jumping past the next group.
            listState.requestScrollToItem(header.index)
        }
        collapsed[module] = true
    }
}

@OptIn(ExperimentalFoundationApi::class)
fun LazyListScope.hubResultHeader(
    sections: HubResultSections, module: String, count: Int,
    titleRes: Int = hubModuleTitle(module), hasNext: Boolean = false,
): Boolean {
    val expanded = sections.expanded(module)
    val key = "result-header:$module"
    stickyHeader(key = key) {
        val title = stringResource(titleRes)
        val label = if (hasNext) stringResource(R.string.hub_value_more_count, count) else count.toString()
        HubResultCardHeader(
            module, title, label, stringResource(R.string.hub_value_group, title, label), expanded,
            stateLabel = stringResource(if (expanded) R.string.hub_value_expanded else R.string.hub_value_collapsed),
            actionLabel = stringResource(if (expanded) R.string.hub_value_collapse else R.string.hub_value_expand),
            onToggle = { sections.toggle(module, key) },
        )
    }
    return expanded
}

fun <T> LazyListScope.hubResultRows(
    sections: HubResultSections, module: String, rows: List<T>, titleRes: Int = hubModuleTitle(module),
    key: (T) -> String, content: @Composable (T) -> Unit,
) {
    if (rows.isEmpty() || !hubResultHeader(sections, module, rows.size, titleRes)) return
    itemsIndexed(rows, key = { _, row -> "result:$module:${key(row)}" }) { index, row ->
        HubResultCardRow(module, last = index == rows.lastIndex) { content(row) }
    }
}

fun LazyListScope.hubValueGroup(
    sections: HubResultSections, module: String, rows: List<HubValueRecord>, profile: String,
    onOpen: (HubEntityRef) -> Boolean = { false }, dismiss: () -> Unit,
) {
    hubResultRows(sections, module, rows, key = { row ->
        with(row.ref) { "$moduleId/$entityKind/$canonicalId" }
    }) { row -> HubValueResult(row, profile, onOpen, dismiss) }
}
