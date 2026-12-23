package com.wordpulse.app.domain

import com.wordpulse.app.data.WordArchiveRow
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordExplorerSearchTest {
    @Test fun regexPreservesEscapesAndUnicodeClasses() = runBlocking {
        val entries = listOf(entry("apple", 1), entry("42", 2), entry("caffè", 3))
        suspend fun matches(pattern: String) = WordExplorer.search(entries, pattern, SearchMode.Regex, SearchSort.Alphabetical)
            .map { it.normalizedWord }

        assertEquals(listOf("apple", "caffè"), matches("^\\D+$"))
        assertEquals(listOf("apple", "caffè"), matches("^\\p{L}+$"))
        assertEquals(listOf("apple"), matches("^APPLE$"))
        assertTrue(matches("(?-i)^APPLE$").isEmpty())
        assertTrue(matches("[").isEmpty())
    }

    @Test fun aTimestampTieUsesTheSameLatestSampleAsSqlSearch() = runBlocking {
        val results = WordExplorer.search(
            listOf(entry("color", 1, 42, "COLOR"), entry("color", 2, 42, "Color")),
            "colour", SearchMode.Similar, SearchSort.Frequency,
        )

        assertEquals("Color", results.single().sampleOriginalWord)
        assertEquals(1, results.single().distance)
    }

    @Test fun nearestNeighborIncludesWordsAddedAfterTheOldestFiveThousand() = runBlocking {
        val oldWords = List(5_001) { index -> entry("distractor$index", index + 1L) }
        val detail = requireNotNull(WordExplorer.detailFor(oldWords + listOf(entry("sunny", 6_000), entry("sunn", 6_001)), "sunny"))

        assertEquals("sunn", detail.closestSimilarWords.first().normalizedWord)
        assertEquals(1, detail.closestSimilarWords.first().distance)
        assertEquals(0.8, detail.closestSimilarWords.first().similarity, 0.0)
        assertEquals(12, detail.closestSimilarWords.size)
    }

    @Test fun similarityStillIncludesTheThresholdAndHonorsTheRequestedLimit() = runBlocking {
        val query = "a".repeat(20)
        val atThreshold = "a".repeat(11) + "b".repeat(9)
        val belowThreshold = "a".repeat(10) + "b".repeat(10)
        val thresholdResults = WordExplorer.search(
            listOf(entry(atThreshold, 1), entry(belowThreshold, 2)), query, SearchMode.Similar, SearchSort.Alphabetical,
        )
        assertEquals(listOf(atThreshold), thresholdResults.map { it.normalizedWord })
        assertEquals(9, thresholdResults.single().distance)

        val many = List(125) { entry("word$it", it + 1L) }
        val results = WordExplorer.search(many, "^word", SearchMode.Regex, SearchSort.Recency, limit = 120)
        assertEquals(120, results.size)
        assertEquals("word124", results.first().normalizedWord)
        assertEquals("word5", results.last().normalizedWord)
    }

    @Test fun cancelledSearchStopsReadingTheArchive() = runBlocking {
        var read = 0
        val search = async {
            val job = currentCoroutineContext().job
            val entries = object : AbstractList<WordArchiveRow>() {
                override val size = 5_000
                override fun get(index: Int): WordArchiveRow {
                    read += 1
                    if (index == 4) job.cancel()
                    return entry("word$index", index + 1L)
                }
            }
            WordExplorer.search(entries, "word", SearchMode.Fuzzy, SearchSort.Frequency)
        }
        assertTrue(runCatching { search.await() }.exceptionOrNull() is CancellationException)
        assertEquals(5, read)
    }

    @Test fun bandedDistancesMatchAnIndependentFullMatrixForEveryCutoff() {
        val random = Random(15)
        fun word() = buildString { repeat(random.nextInt(22)) { append("abcè"[random.nextInt(4)]) } }
        repeat(200) {
            val left = word()
            val right = word()
            val expected = fullMatrixDistance(left, right)
            assertEquals(expected, Levenshtein.distance(left, right))
            for (limit in 0..expected + 2) {
                val admitted = expected.takeIf { it <= limit }
                assertEquals("$left / $right at $limit", admitted, Levenshtein.distanceAtMost(left, right, limit))
                assertEquals(admitted, Levenshtein.distanceAtMost(right, left, limit))
            }
        }
    }

    private fun fullMatrixDistance(left: String, right: String): Int {
        val table = Array(left.length + 1) { row -> IntArray(right.length + 1) { column -> if (row == 0) column else row } }
        for (row in 1..left.length) {
            for (column in 1..right.length) {
                val substitute = if (left[row - 1] == right[column - 1]) 0 else 1
                table[row][column] = minOf(table[row - 1][column] + 1, table[row][column - 1] + 1, table[row - 1][column - 1] + substitute)
            }
        }
        return table[left.length][right.length]
    }

    private fun entry(word: String, id: Long, time: Long = id, original: String = word) = WordArchiveRow(
        id = id,
        originalWord = original,
        normalizedWord = word,
        createdAtUtcMs = time,
        sessionId = "search-fixture",
    )
}
