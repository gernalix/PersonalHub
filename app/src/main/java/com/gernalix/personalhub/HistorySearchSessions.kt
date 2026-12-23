package com.gernalix.personalhub

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.capsules.history.HistoryQueryCapsule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Profile, route and locale identify independent retained result sets. */
internal data class HistorySessionRoute(
    val profile: String, val scope: String?, val event: String?, val modules: List<String>,
    val query: String, val from: Long?, val to: Long?, val kind: String?, val entity: String?, val locale: String,
    val related: HistorySelection? = null,
)

internal data class HistoryPageKey(val request: Pair<HistoryQueryCapsule.Filter, Boolean>, val revision: List<Long>,
    val before: HistoryQueryCapsule.Cursor?)
internal data class HistoryLoadedPage(val next: HistoryQueryCapsule.Cursor?, val items: List<ActivityUiItem>)

internal data class HistoryVisiblePages(
    val items: List<ActivityUiItem>,
    val next: HistoryQueryCapsule.Cursor?,
    val revision: List<Long>,
    val pageCount: Int,
)

internal class HistorySearchSession(modules: List<String>, query: String, from: String, to: String,
    scope: CoroutineScope, dispatcher: CoroutineDispatcher) {
    val pages = HistoryQueryCache<HistoryPageKey, HistoryLoadedPage>(scope, dispatcher)
    val selectedModules = mutableStateOf(modules)
    val query = mutableStateOf(query)
    val from = mutableStateOf(from)
    val to = mutableStateOf(to)
    val records = mutableStateOf(false)
    val entries = mutableStateOf<List<ActivityUiItem>>(emptyList())
    val nextPage = mutableStateOf<HistoryQueryCapsule.Cursor?>(null)
    val listState = LazyListState()
    @Volatile var loadedRequest: Pair<HistoryQueryCapsule.Filter, Boolean>? = null
    @Volatile var loadedRevision: List<Long>? = null
    var loadedPageCount = 0
    @Volatile var fullLoads = 0
    @Volatile var revisionChecks = 0

    fun reusable(request: Pair<HistoryQueryCapsule.Filter, Boolean>, revision: List<Long>) =
        loadedRequest == request && loadedRevision == revision
}

internal class HistorySearchSessions(private val pageDispatcher: CoroutineDispatcher = Dispatchers.IO) : ViewModel() {
    private val sessions = LinkedHashMap<HistorySessionRoute, HistorySearchSession>(8, .75f, true)
    private val changed = MutableStateFlow(0L)
    val changes = changed.asStateFlow()
    private val observer: () -> Unit = { changed.update { it + 1 } }

    init { DatabaseGate.addMutationObserver(observer) }

    fun session(route: HistorySessionRoute, modules: List<String>, from: String, to: String): HistorySearchSession =
        sessions.getOrPut(route) {
            HistorySearchSession(modules, route.query, from, to, viewModelScope, pageDispatcher).apply {
                records.value = route.related?.records == true
            }
        }.also {
            // Bound routes, while retaining all loaded pages/scroll of an active session.
            while (sessions.size > 8) sessions.remove(sessions.keys.first())?.pages?.close()
        }

    override fun onCleared() {
        DatabaseGate.removeMutationObserver(observer)
        sessions.values.forEach { it.pages.close() }
    }
}
