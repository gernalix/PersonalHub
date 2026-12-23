package com.gernalix.personalhub.core.hubcontext

import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

private const val MAX_ADAPTER_RESULTS = 100

/**
 * Canonical cross-module search/filter specification.
 *
 * The spec is intentionally persistence-friendly so module UIs can store it as a saved query
 * without inventing a second search model. Persisting named searches remains the caller's concern.
 */
data class HubSearchQuery(
    val text: String = "",
    val modules: Set<String> = emptySet(),
    val entityKinds: Set<String> = emptySet(),
    val capabilities: Set<String> = emptySet(),
    val includeArchived: Boolean = false,
    val perAdapterLimit: Int = 25,
    val limit: Int = 100,
) {
    init {
        require(perAdapterLimit in 1..MAX_ADAPTER_RESULTS)
        require(limit in 1..500)
    }

    fun normalized(): HubSearchQuery = copy(
        text = text.trim(),
        modules = modules.map(String::trim).filter(String::isNotEmpty).toSortedSet(),
        entityKinds = entityKinds.map(String::trim).filter(String::isNotEmpty).toSortedSet(),
        capabilities = capabilities.map(String::trim).filter(String::isNotEmpty).toSortedSet(),
    )
}

data class HubSearchResult(
    val summary: HubEntitySummary,
    val rank: Int,
)

data class HubSearchPage(
    val query: HubSearchQuery,
    val results: List<HubSearchResult>,
    val incomplete: Boolean = false,
)

class HubSearchEngine(
    private val adapters: () -> Collection<HubEntityAdapter>,
) {
    suspend fun search(rawQuery: HubSearchQuery, excludedRefs: Set<HubEntityRef> = emptySet()): HubSearchPage {
        val query = rawQuery.normalized()
        val excludedByAdapter = excludedRefs.groupingBy { it.moduleId to it.entityKind }.eachCount()
        val eligible = adapters().filter { adapter ->
            (query.modules.isEmpty() || adapter.moduleId in query.modules) &&
                (query.entityKinds.isEmpty() || adapter.entityKind in query.entityKinds) &&
                (query.capabilities.isEmpty() || query.capabilities.all(adapter.capabilities::contains))
        }

        val candidates = coroutineScope {
            eligible.map { adapter ->
                async(Dispatchers.IO) {
                    try {
                        val excludedCount = excludedByAdapter[adapter.moduleId to adapter.entityKind] ?: 0
                        // Ask for replacements for selected rows without exceeding the adapter's existing cap.
                        val extra = excludedCount.coerceAtMost(MAX_ADAPTER_RESULTS - query.perAdapterLimit)
                        val rows = adapter.search(query.text, query.perAdapterLimit + extra)
                        if (excludedCount == 0) rows else rows.asSequence()
                            .filterNot { it.ref in excludedRefs }
                            .take(query.perAdapterLimit)
                            .toList()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }

        return withContext(Dispatchers.Default) {
            val needle = query.text.lowercase()
            val results = candidates
                .asSequence()
                .filterNotNull()
                .flatten()
                .filter { query.includeArchived || it.lifecycle == HubEntityLifecycle.ACTIVE }
                .map { summary ->
                    val label = summary.label.lowercase()
                    RankedCandidate(summary, rank(needle, label, summary.description), label, stableKey(summary.ref))
                }
                .sortedWith(
                    compareByDescending<RankedCandidate> { it.rank }
                        .thenBy { it.label }
                        .thenBy { it.key },
                )
                .distinctBy { it.summary.ref }
                .take(query.limit)
                .map { HubSearchResult(it.summary, it.rank) }
                .toList()
            HubSearchPage(query, results, incomplete = candidates.any { it == null })
        }
    }

    private data class RankedCandidate(
        val summary: HubEntitySummary,
        val rank: Int,
        val label: String,
        val key: String,
    )

    private fun rank(needle: String, label: String, description: String?): Int {
        if (needle.isEmpty()) return 0
        if (label == needle) return 500
        if (label.startsWith(needle)) return 400
        if (label.contains(needle)) return 300

        val detail = description.orEmpty().lowercase()
        return when {
            detail.startsWith(needle) -> 200
            detail.contains(needle) -> 100
            else -> 0
        }
    }

    private fun stableKey(ref: HubEntityRef): String =
        "${ref.moduleId}/${ref.entityKind}/${ref.canonicalId}"
}
