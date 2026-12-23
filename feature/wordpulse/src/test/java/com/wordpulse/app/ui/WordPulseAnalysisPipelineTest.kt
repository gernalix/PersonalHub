package com.wordpulse.app.ui

import com.wordpulse.app.data.DashboardSnapshot
import com.wordpulse.app.data.TimeProvider
import com.wordpulse.app.data.WordArchiveRow
import com.wordpulse.app.domain.CorrectionMetrics
import com.wordpulse.app.domain.DashboardMetrics
import com.wordpulse.app.domain.SearchMode
import com.wordpulse.app.domain.SearchSort
import com.wordpulse.app.domain.TimelineEntry
import com.wordpulse.app.domain.WordExplorer
import com.wordpulse.app.domain.WordMetrics
import com.wordpulse.app.domain.WordSearchResult
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WordPulseAnalysisPipelineTest {
    @Test fun onlyArchiveSessionAndCalendarDayChangesRunFullAnalysis() = runTest {
        var now = 1_000L
        val initialWord = WordArchiveRow(1, "one", "one", now, "first")
        val archive = MutableStateFlow(listOf(initialWord))
        val dashboard = MutableStateFlow(
            DashboardSnapshot(todaysWords = 1, dayStartUtcMs = 0, currentSessionId = "first"),
        )
        val calculations = mutableListOf<Triple<List<WordArchiveRow>, String?, Long>>()
        var details = 0
        var rendered = WordPulseUiState()
        val pipeline = WordPulseUiStatePipeline(
            timeProvider = object : TimeProvider { override fun nowUtcMs() = now },
            zoneId = ZoneOffset.UTC,
            analysisDispatcher = StandardTestDispatcher(testScheduler),
            metricsCalculator = { rows, sessionId, timestamp, _ ->
                calculations += Triple(rows, sessionId, timestamp)
                WordMetrics()
            },
            detailProvider = { _, _ ->
                details += 1
                null
            },
        )
        backgroundScope.launch {
            pipeline.create(
                searchRequest = flowOf(WordSearchRequest()),
                detailRequest = flowOf(WordDetailRequest("one")),
                entries = archive,
                sessions = flowOf(emptyList()),
                dashboardSnapshot = dashboard,
                correctionMetricsFor = { flowOf(CorrectionMetrics()) },
                timelineFor = { flowOf(emptyList()) },
                searchResultsFor = { flowOf(emptyList()) },
            ).collect { rendered = it }
        }
        runCurrent()
        assertEquals(listOf(Triple(listOf(initialWord), "first", 1_000L)), calculations)
        assertEquals(1, details)

        dashboard.value = dashboard.value.copy(
            todaysWords = 2,
            currentSessionStartedAtUtcMs = 800L,
            currentSessionLatestWordUtcMs = 1_000L,
        )
        runCurrent()
        assertEquals(2, rendered.metrics.general.todaysWords)
        assertEquals(1_000L, rendered.metrics.dashboard.latestWordAtUtcMs)
        assertEquals(200L, rendered.metrics.dashboard.currentSessionDurationMs)
        assertEquals(1, calculations.size)
        assertEquals(1, details)

        val edited = initialWord.copy(originalWord = "ONE")
        archive.value = listOf(edited)
        runCurrent()
        assertEquals(listOf(edited), calculations.last().first)
        assertEquals(2, calculations.size)
        assertEquals(2, details)

        dashboard.value = dashboard.value.copy(currentSessionId = "second")
        runCurrent()
        assertEquals("second", calculations.last().second)
        assertEquals(3, calculations.size)

        now = 86_400_001L
        dashboard.value = dashboard.value.copy(todaysWords = 0, dayStartUtcMs = 86_400_000L)
        runCurrent()
        assertEquals(now, calculations.last().third)
        assertEquals(4, calculations.size)
        assertEquals(2, details)
        assertEquals(0, rendered.metrics.general.todaysWords)
    }

    @Test fun changingSessionClearsPreviousStatsWhileNewQueriesArePending() = runTest {
        val firstEvent = TimelineEntry(1, "old", "old", 1_000, null, 3, 1, null, null)
        val secondEvent = TimelineEntry(2, "new", "new", 5_000, null, 3, 1, null, null)
        val firstTimeline = MutableStateFlow(listOf(firstEvent))
        val secondTimeline = CompletableDeferred<List<TimelineEntry>>()
        val secondCorrections = CompletableDeferred<CorrectionMetrics>()
        val secondMetrics = CompletableDeferred<WordMetrics>()
        val dashboard = MutableStateFlow(DashboardSnapshot(
            totalWords = 8,
            todaysWords = 4,
            currentSessionWords = 3,
            currentSessionStartedAtUtcMs = 800,
            currentSessionLatestWordUtcMs = 1_000,
            dayStartUtcMs = 0,
            currentSessionId = "first",
        ))
        val states = mutableListOf<WordPulseUiState>()
        backgroundScope.launch {
            WordPulseUiStatePipeline(
                timeProvider = object : TimeProvider { override fun nowUtcMs() = 2_000L },
                zoneId = ZoneOffset.UTC,
                analysisDispatcher = StandardTestDispatcher(testScheduler),
                metricsCalculator = { _, sessionId, _, _ ->
                    if (sessionId == "first") WordMetrics(dashboard = DashboardMetrics(flowScore = 73.0))
                    else secondMetrics.await()
                },
            ).create(
                searchRequest = flowOf(WordSearchRequest()),
                detailRequest = flowOf(null),
                entries = flowOf(emptyList()),
                sessions = flowOf(emptyList()),
                dashboardSnapshot = dashboard,
                correctionMetricsFor = { sessionId ->
                    if (sessionId == "first") flowOf(CorrectionMetrics(currentSessionCorrections = 9))
                    else flow { emit(secondCorrections.await()) }
                },
                timelineFor = { sessionId ->
                    if (sessionId == "first") firstTimeline else flow { emit(secondTimeline.await()) }
                },
                searchResultsFor = { flowOf(emptyList()) },
            ).collect { states += it }
        }
        runCurrent()
        val before = states.last()
        assertEquals("first", before.currentSessionId)
        assertEquals(3, before.metrics.dashboard.currentSessionWords)
        assertEquals(73.0, before.metrics.dashboard.flowScore, 0.0)
        assertEquals(9, before.metrics.corrections.currentSessionCorrections)
        assertEquals(listOf(firstEvent), before.metrics.timeline)

        dashboard.value = dashboard.value.copy(
            currentSessionId = "second",
            currentSessionWords = 0,
            currentSessionStartedAtUtcMs = 4_000,
            currentSessionLatestWordUtcMs = null,
        )
        firstTimeline.value = listOf(firstEvent, firstEvent.copy(id = 3))
        runCurrent()
        val pending = states.last()
        assertEquals("second", pending.currentSessionId)
        assertEquals(0, pending.metrics.dashboard.currentSessionWords)
        assertNull(pending.metrics.dashboard.latestWordAtUtcMs)
        assertNull(pending.metrics.dashboard.currentSessionDurationMs)
        assertEquals(0.0, pending.metrics.dashboard.flowScore, 0.0)
        assertEquals(0, pending.metrics.corrections.currentSessionCorrections)
        assertTrue(pending.metrics.timeline.isEmpty())
        assertEquals(8, pending.metrics.general.totalSubmittedWords)
        assertEquals(4, pending.metrics.dashboard.wordsToday)

        secondTimeline.complete(listOf(secondEvent))
        secondCorrections.complete(CorrectionMetrics(currentSessionCorrections = 1))
        secondMetrics.complete(WordMetrics(dashboard = DashboardMetrics(flowScore = 50.0)))
        runCurrent()
        val loaded = states.last()
        assertEquals(listOf(secondEvent), loaded.metrics.timeline)
        assertEquals(1, loaded.metrics.corrections.currentSessionCorrections)
        assertEquals(50.0, loaded.metrics.dashboard.flowScore, 0.0)
        assertTrue(states.filter { it.currentSessionId == "second" }.all { state ->
            state.metrics.dashboard.currentSessionWords == 0 &&
                state.metrics.dashboard.latestWordAtUtcMs == null &&
                state.metrics.dashboard.flowScore != 73.0 &&
                state.metrics.corrections.currentSessionCorrections != 9 &&
                state.metrics.timeline.none { it.originalWord == "old" }
        })
    }

    @Test fun resultsBelongToTheCurrentSearchAcrossFilterChangesAndAReturnToTheSameQuery() = runTest {
        val initial = WordSearchRequest(query = "one")
        val filtered = WordSearchRequest(query = "two", mode = SearchMode.Prefix, sort = SearchSort.Recency)
        val repeated = WordSearchRequest(query = "one")
        val searchRequest = MutableStateFlow(initial)
        val firstResult = WordSearchResult("one", "one", 1, 1_000, 3)
        val responses = mapOf(
            initial to CompletableDeferred(listOf(firstResult)),
            filtered to CompletableDeferred(),
            repeated to CompletableDeferred(),
        )
        var rendered = WordPulseUiState()
        backgroundScope.launch {
            WordPulseUiStatePipeline(
                timeProvider = object : TimeProvider { override fun nowUtcMs() = 1_000L },
                zoneId = ZoneOffset.UTC,
                analysisDispatcher = StandardTestDispatcher(testScheduler),
            ).create(
                searchRequest = searchRequest,
                detailRequest = flowOf(null),
                entries = flowOf(emptyList()),
                sessions = flowOf(emptyList()),
                dashboardSnapshot = flowOf(DashboardSnapshot(dayStartUtcMs = 0, currentSessionId = "first")),
                correctionMetricsFor = { flowOf(CorrectionMetrics()) },
                timelineFor = { flowOf(emptyList()) },
                searchResultsFor = { request -> flow { emit(responses.getValue(request).await()) } },
            ).collect { rendered = it }
        }
        runCurrent()
        assertEquals(listOf(firstResult), rendered.searchResults)
        assertFalse(rendered.searchLoading)

        searchRequest.value = filtered
        runCurrent()
        assertEquals("two", rendered.searchQuery)
        assertEquals(SearchMode.Prefix, rendered.searchMode)
        assertEquals(SearchSort.Recency, rendered.searchSort)
        assertEquals(emptyList<WordSearchResult>(), rendered.searchResults)
        assertTrue(rendered.searchLoading)

        searchRequest.value = repeated
        runCurrent()
        assertEquals("one", rendered.searchQuery)
        assertEquals(SearchMode.Substring, rendered.searchMode)
        assertEquals(SearchSort.Frequency, rendered.searchSort)
        assertEquals(emptyList<WordSearchResult>(), rendered.searchResults)
        assertTrue(rendered.searchLoading)

        responses.getValue(filtered).complete(listOf(WordSearchResult("two", "two", 1, 2_000, 3)))
        runCurrent()
        assertEquals(emptyList<WordSearchResult>(), rendered.searchResults)
        assertTrue(rendered.searchLoading)

        responses.getValue(repeated).complete(emptyList())
        runCurrent()
        assertEquals(emptyList<WordSearchResult>(), rendered.searchResults)
        assertFalse(rendered.searchLoading)
    }

    @Test fun detailClosesWhileAnotherWordLoadsAndStaysClosedAfterDismissal() = runTest {
        val rows = listOf(
            WordArchiveRow(1, "one", "one", 1_000, "first"),
            WordArchiveRow(2, "two", "two", 2_000, "first"),
        )
        val detailRequest = MutableStateFlow<WordDetailRequest?>(WordDetailRequest("one"))
        val nextDetail = CompletableDeferred<Unit>()
        var rendered = WordPulseUiState()
        backgroundScope.launch {
            WordPulseUiStatePipeline(
                timeProvider = object : TimeProvider { override fun nowUtcMs() = 2_000L },
                zoneId = ZoneOffset.UTC,
                analysisDispatcher = StandardTestDispatcher(testScheduler),
                detailProvider = { entries, word ->
                    if (word == "two") nextDetail.await()
                    WordExplorer.detailFor(entries, word)
                },
            ).create(
                searchRequest = flowOf(WordSearchRequest()),
                detailRequest = detailRequest,
                entries = flowOf(rows),
                sessions = flowOf(emptyList()),
                dashboardSnapshot = flowOf(DashboardSnapshot(dayStartUtcMs = 0, currentSessionId = "first")),
                correctionMetricsFor = { flowOf(CorrectionMetrics()) },
                timelineFor = { flowOf(emptyList()) },
                searchResultsFor = { flowOf(emptyList()) },
            ).collect { rendered = it }
        }
        runCurrent()
        assertEquals("one", rendered.selectedWordDetail?.normalizedWord)

        detailRequest.value = WordDetailRequest("two")
        runCurrent()
        assertNull(rendered.selectedWordDetail)

        detailRequest.value = null
        nextDetail.complete(Unit)
        runCurrent()
        assertNull(rendered.selectedWordDetail)

        detailRequest.value = WordDetailRequest("two")
        runCurrent()
        assertEquals("two", rendered.selectedWordDetail?.normalizedWord)

        detailRequest.value = null
        runCurrent()
        assertNull(rendered.selectedWordDetail)
    }
}
