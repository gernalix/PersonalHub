package com.wordpulse.app.domain

import com.wordpulse.app.data.WordArchiveRow
import java.util.PriorityQueue
import kotlin.math.ceil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object WordExplorer {
    private const val MAX_NEIGHBORS = 12
    private const val MIN_SIMILARITY = 0.55
    private val entryOrder = compareBy<WordArchiveRow> { it.createdAtUtcMs }.thenBy { it.id }
    private val neighborOrder = compareBy<RankedNeighbor> { it.neighbor.distance }
        .thenByDescending { it.neighbor.occurrences }
        .thenComparator { left, right -> entryOrder.compare(left.firstOccurrence, right.firstOccurrence) }

    suspend fun search(
        entries: List<WordArchiveRow>,
        query: String,
        mode: SearchMode,
        sort: SearchSort,
        limit: Int = 100,
    ): List<WordSearchResult> {
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val searchText = if (mode == SearchMode.Regex) query else TextNormalizer.normalize(query)
        val maxFuzzyDistance = fuzzyLimit(searchText.length)

        val matcher: ((String) -> Int?)? = if (searchText.isBlank()) null else when (mode) {
            SearchMode.Substring -> { word -> if (word.contains(searchText)) 0 else null }
            SearchMode.Prefix -> { word -> if (word.startsWith(searchText)) 0 else null }
            SearchMode.Suffix -> { word -> if (word.endsWith(searchText)) 0 else null }
            SearchMode.Fuzzy -> { word ->
                Levenshtein.distanceAtMost(searchText, word, maxFuzzyDistance, checkpoint)
            }
            SearchMode.Similar -> { word ->
                // Round the band up, then apply the original similarity threshold exactly.
                val similarityBound = ceil((1.0 - MIN_SIMILARITY) * maxOf(searchText.length, word.length)).toInt()
                Levenshtein.distanceAtMost(searchText, word, maxOf(maxFuzzyDistance, similarityBound), checkpoint)
                    ?.takeIf { it <= maxFuzzyDistance || Levenshtein.similarity(searchText, word, it) >= MIN_SIMILARITY }
            }
            SearchMode.Regex -> regexMatcher(searchText)
        }

        return summarize(entries, checkpoint).mapNotNull { (key, group) ->
            checkpoint()
            val distance = matcher?.invoke(key)
            if (matcher != null && distance == null) return@mapNotNull null
            WordSearchResult(
                normalizedWord = key,
                sampleOriginalWord = group.latest.originalWord,
                occurrences = group.count,
                latestOccurrenceUtcMs = group.latest.createdAtUtcMs,
                length = group.latest.originalWord.length,
                distance = distance,
            )
        }
            .sortBy(sort)
            .take(limit)
    }

    suspend fun detailFor(entries: List<WordArchiveRow>, normalizedWord: String): WordDetail? {
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val occurrences = entries.filter {
            checkpoint()
            it.normalizedWord == normalizedWord
        }.sortedWith(entryOrder)
        if (occurrences.isEmpty()) return null

        val intervals = occurrences.zipWithNext { previous, current -> current.createdAtUtcMs - previous.createdAtUtcMs }
        val sample = occurrences.last().originalWord
        return WordDetail(
            normalizedWord = normalizedWord,
            sampleOriginalWord = sample,
            totalOccurrences = occurrences.size,
            firstOccurrenceUtcMs = occurrences.first().createdAtUtcMs,
            latestOccurrenceUtcMs = occurrences.last().createdAtUtcMs,
            sessionIds = occurrences.map { it.sessionId }.distinct(),
            averageIntervalBetweenOccurrencesMs = intervals.takeIf { it.isNotEmpty() }?.average(),
            longestIntervalBetweenOccurrencesMs = intervals.maxOrNull(),
            shortestIntervalBetweenOccurrencesMs = intervals.minOrNull(),
            closestSimilarWords = nearestNeighbors(summarize(entries, checkpoint), normalizedWord, checkpoint),
            prefix = normalizedWord.take(4),
            suffix = normalizedWord.takeLast(4),
            detectedFragments = normalizedWord.fragments(),
        )
    }

    private class Occurrences(var first: WordArchiveRow, var latest: WordArchiveRow = first, var count: Int = 1)

    private fun summarize(entries: List<WordArchiveRow>, checkpoint: () -> Unit): Map<String, Occurrences> =
        buildMap {
            entries.forEach { entry ->
                checkpoint()
                val key = entry.normalizedWord
                val group = get(key)
                if (group == null) {
                    put(key, Occurrences(entry))
                } else {
                    group.count += 1
                    if (entryOrder.compare(entry, group.first) < 0) group.first = entry
                    if (entryOrder.compare(entry, group.latest) > 0) group.latest = entry
                }
            }
        }

    private fun List<WordSearchResult>.sortBy(sort: SearchSort): List<WordSearchResult> =
        when (sort) {
            SearchSort.Frequency -> sortedWith(compareByDescending<WordSearchResult> { it.occurrences }
                .thenBy { it.distance ?: Int.MAX_VALUE }
                .thenByDescending { it.latestOccurrenceUtcMs })
            SearchSort.Recency -> sortedByDescending { it.latestOccurrenceUtcMs }
            SearchSort.Alphabetical -> sortedBy { it.normalizedWord }
            SearchSort.Length -> sortedWith(compareBy<WordSearchResult> { it.length }.thenBy { it.normalizedWord })
        }

    private fun regexMatcher(pattern: String): (String) -> Int? {
        val regex = runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
        return { word -> if (regex?.containsMatchIn(word) == true) 0 else null }
    }

    private data class RankedNeighbor(val neighbor: WordNeighbor, val firstOccurrence: WordArchiveRow)

    private fun nearestNeighbors(groups: Map<String, Occurrences>, normalizedWord: String, checkpoint: () -> Unit): List<WordNeighbor> {
        val best = PriorityQueue(MAX_NEIGHBORS, neighborOrder.reversed())
        for ((candidate, group) in groups) {
            checkpoint()
            if (candidate == normalizedWord) continue
            val worst = best.peek()?.takeIf { best.size == MAX_NEIGHBORS }
            val limit = worst?.neighbor?.distance ?: maxOf(normalizedWord.length, candidate.length)
            val distance = Levenshtein.distanceAtMost(normalizedWord, candidate, limit, checkpoint) ?: continue
            val ranked = RankedNeighbor(
                WordNeighbor(
                    normalizedWord = candidate,
                    sampleOriginalWord = group.latest.originalWord,
                    distance = distance,
                    similarity = Levenshtein.similarity(normalizedWord, candidate, distance),
                    occurrences = group.count,
                ),
                group.first,
            )
            if (worst == null || neighborOrder.compare(ranked, worst) < 0) {
                if (worst != null) best.remove()
                best.add(ranked)
            }
        }
        return best.sortedWith(neighborOrder).map { it.neighbor }
    }

    private fun fuzzyLimit(length: Int): Int =
        when {
            length <= 4 -> 1
            length <= 8 -> 2
            else -> 3
        }

    private fun String.fragments(): List<String> =
        (3..minOf(5, length))
            .flatMap { size -> windowed(size) }
            .distinct()
            .take(24)
}
