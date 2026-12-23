package com.gernalix.personalhub.notifications.capsules.archive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

internal data class ArchiveQueryPage<Row, Cursor>(val rows: List<Row>, val next: Cursor?)

@Composable
internal fun <Row : Any, Cursor : Any> LoadArchivePages(
    state: ArchivePageState<Row, Cursor>,
    revision: Long,
    rowKey: (Row) -> Any,
    loadPage: (Cursor?) -> ArchiveQueryPage<Row, Cursor>,
) {
    val currentRevision by rememberUpdatedState(revision)
    val currentRowKey by rememberUpdatedState(rowKey)
    val currentLoadPage by rememberUpdatedState(loadPage)
    LaunchedEffect(state) {
        snapshotFlow { Triple(currentRevision, state.requestedPages, state.retryCount) }
            .conflate()
            .collect { request -> state.refresh(request.first, currentRowKey, currentLoadPage) }
    }
}

internal class ArchivePageState<Row : Any, Cursor : Any> {
    var rows by mutableStateOf(emptyList<Row>())
        private set
    private var cursor by mutableStateOf<Cursor?>(null)
    val hasMore: Boolean get() = cursor != null
    var loading by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set
    var requestedPages by mutableIntStateOf(1)
        private set
    var retryCount by mutableIntStateOf(0)
        private set
    private var loadedPages = 0
    private var loadedRevision: Long? = null
    private var activeLoad: Any? = null

    fun requestMore() {
        if (!loading && !failed && hasMore) requestedPages = loadedPages + 1
    }

    fun retry() {
        if (!loading && failed) retryCount++
    }

    suspend fun refresh(revision: Long, rowKey: (Row) -> Any, loadPage: (Cursor?) -> ArchiveQueryPage<Row, Cursor>) {
        val append = loadedRevision == revision
        val depth = requestedPages
        if (append && (loadedPages >= depth || !hasMore)) return

        val request = Any()
        activeLoad = request
        loading = true
        var pageCount = if (append) loadedPages else 0
        var next = if (append) cursor else null
        val prior = if (append) rows else emptyList()
        try {
            trackArchiveOperation({ failed = it }) {
                val result = withContext(Dispatchers.IO) {
                    buildList {
                        addAll(prior)
                        while (pageCount < depth && (pageCount == 0 || next != null)) {
                            currentCoroutineContext().ensureActive()
                            val page = loadPage(next)
                            addAll(page.rows)
                            next = page.next
                            pageCount++
                        }
                    }.distinctBy(rowKey)
                }
                rows = result
                cursor = next
                loadedPages = pageCount
                loadedRevision = revision
            }
        } finally {
            if (activeLoad === request) {
                loading = false
                activeLoad = null
            }
        }
    }
}

internal suspend inline fun trackArchiveOperation(onFailureChanged: (Boolean) -> Unit, operation: () -> Unit) {
    val failed = try {
        operation()
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        true
    }
    currentCoroutineContext().ensureActive()
    onFailureChanged(failed)
}
