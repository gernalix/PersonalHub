package com.wordpulse.app.ui

import com.wordpulse.app.data.DashboardSnapshot
import com.wordpulse.app.data.SessionSummaryRow
import com.wordpulse.app.data.TimeProvider
import com.wordpulse.app.data.WordArchiveRow
import com.wordpulse.app.domain.CorrectionMetrics
import com.wordpulse.app.domain.MetricsCalculator
import com.wordpulse.app.domain.SearchMode
import com.wordpulse.app.domain.SearchSort
import com.wordpulse.app.domain.TimelineEntry
import com.wordpulse.app.domain.WordDetail
import com.wordpulse.app.domain.WordExplorer
import com.wordpulse.app.domain.WordMetrics
import com.wordpulse.app.domain.WordSearchResult
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart

internal class WordSearchRequest(
    val query: String = "",
    val mode: SearchMode = SearchMode.Substring,
    val sort: SearchSort = SearchSort.Frequency,
)

internal class WordDetailRequest(val normalizedWord: String)

internal class WordPulseUiStatePipeline(
    private val timeProvider: TimeProvider,
    private val zoneId: ZoneId,
    private val analysisDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val metricsCalculator: suspend (List<WordArchiveRow>, String?, Long, ZoneId) -> WordMetrics = { entries, sessionId, now, zone ->
        MetricsCalculator.calculate(
            entries = entries,
            currentSessionId = sessionId,
            nowUtcMs = now,
            zoneId = zone,
        )
    },
    private val detailProvider: suspend (List<WordArchiveRow>, String) -> WordDetail? = WordExplorer::detailFor,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun create(
        searchRequest: Flow<WordSearchRequest>,
        detailRequest: Flow<WordDetailRequest?>,
        entries: Flow<List<WordArchiveRow>>,
        sessions: Flow<List<SessionSummaryRow>>,
        dashboardSnapshot: Flow<DashboardSnapshot>,
        correctionMetricsFor: (String) -> Flow<CorrectionMetrics>,
        timelineFor: (String) -> Flow<List<TimelineEntry>>,
        searchResultsFor: (WordSearchRequest) -> Flow<List<WordSearchResult>>,
    ): Flow<WordPulseUiState> {
        val searchResponses = searchRequest.flatMapLatest { request ->
            searchResultsFor(request)
                .map { WordSearchResponse(request, it) }
                .onStart { emit(WordSearchResponse(request, null)) }
        }
        val searchState = combine(searchRequest, searchResponses) { request, response ->
            // A newly entered search can have the same settings as a cancelled one.
            WordSearchResponse(request, response.results.takeIf { request === response.request })
        }

        val metricsContext = dashboardSnapshot
            .mapNotNull { snapshot -> snapshot.dayStartUtcMs?.let { snapshot.currentSessionId to it } }
            .distinctUntilChanged()
        val metricsState = combine(entries, metricsContext) { wordEntries, (sessionId, _) ->
            SessionMetrics(sessionId, metricsCalculator(wordEntries, sessionId, timeProvider.nowUtcMs(), zoneId))
        }.flowOn(analysisDispatcher)
            .onStart { emit(SessionMetrics(null, WordMetrics())) }

        val detailResponses = combine(entries, detailRequest, ::Pair)
            .mapLatest { (wordEntries, request) ->
                WordDetailResponse(request, request?.let { detailProvider(wordEntries, it.normalizedWord) })
            }
            .flowOn(analysisDispatcher)
            .onStart { emit(WordDetailResponse(null, null)) }
        val selectedWordDetailState = combine(detailRequest, detailResponses) { request, response ->
            response.detail.takeIf { request === response.request }
        }

        val sessionInsights = dashboardSnapshot.map { it.currentSessionId }
            .distinctUntilChanged()
            .flatMapLatest { sessionId ->
                if (sessionId == null) {
                    flowOf(SessionInsights(null, CorrectionMetrics(), emptyList()))
                } else {
                    combine(
                        correctionMetricsFor(sessionId).onStart { emit(CorrectionMetrics()) },
                        timelineFor(sessionId).onStart { emit(emptyList()) },
                    ) { corrections, timeline -> SessionInsights(sessionId, corrections, timeline) }
                }
            }

        val metricsWithDashboard = combine(
            metricsState,
            dashboardSnapshot,
            sessionInsights,
        ) { analysis, snapshot, insights ->
            val sessionId = snapshot.currentSessionId
            val metrics = analysis.metrics.takeIf { analysis.sessionId == sessionId } ?: WordMetrics()
            val currentInsights = insights.takeIf { it.sessionId == sessionId }
            SessionMetrics(
                sessionId = sessionId,
                metrics = metrics.withDashboardSnapshot(
                    snapshot = snapshot,
                    timeline = currentInsights?.timeline.orEmpty(),
                ).copy(corrections = currentInsights?.corrections ?: CorrectionMetrics()),
            )
        }

        return combine(
            searchState,
            sessions,
            metricsWithDashboard,
            selectedWordDetailState,
        ) { search, sessionRows, dashboard, selectedWordDetail ->
            WordPulseUiState(
                searchQuery = search.request.query,
                searchMode = search.request.mode,
                searchSort = search.request.sort,
                currentSessionId = dashboard.sessionId,
                sessions = sessionRows,
                searchResults = search.results.orEmpty(),
                selectedWordDetail = selectedWordDetail,
                metrics = dashboard.metrics,
                isReady = dashboard.sessionId != null,
                searchLoading = search.results == null,
            )
        }
    }
}

private data class WordSearchResponse(
    val request: WordSearchRequest,
    val results: List<WordSearchResult>?,
)

private data class WordDetailResponse(
    val request: WordDetailRequest?,
    val detail: WordDetail?,
)

private data class SessionMetrics(
    val sessionId: String?,
    val metrics: WordMetrics,
)

private data class SessionInsights(
    val sessionId: String?,
    val corrections: CorrectionMetrics,
    val timeline: List<TimelineEntry>,
)

private fun WordMetrics.withDashboardSnapshot(
    snapshot: DashboardSnapshot,
    timeline: List<TimelineEntry>,
): WordMetrics {
    val duplicateCount = (snapshot.totalWords - snapshot.uniqueWords).coerceAtLeast(0)
    val duplicatePercentage = if (snapshot.totalWords == 0) {
        0.0
    } else {
        duplicateCount.toDouble() / snapshot.totalWords.toDouble() * 100.0
    }
    val sessionDurationMs = snapshot.currentSessionStartedAtUtcMs
        ?.let { startedAt ->
            snapshot.currentSessionLatestWordUtcMs?.let { latestAt ->
                (latestAt - startedAt).coerceAtLeast(0L)
            }
        }

    return copy(
        general = general.copy(
            totalSubmittedWords = snapshot.totalWords,
            uniqueWords = snapshot.uniqueWords,
            duplicateCount = duplicateCount,
            duplicatePercentage = duplicatePercentage,
            todaysWords = snapshot.todaysWords,
            lastSevenDaysWords = snapshot.lastSevenDaysWords,
            currentSessionWords = snapshot.currentSessionWords,
        ),
        dashboard = dashboard.copy(
            currentSessionWords = snapshot.currentSessionWords,
            wordsToday = snapshot.todaysWords,
            currentStreak = timeline.currentNoveltyStreak(),
            repetitionScore = duplicatePercentage.roundToInt().toDouble().coerceIn(0.0, 100.0),
            latestWordAtUtcMs = snapshot.currentSessionLatestWordUtcMs,
            currentSessionDurationMs = sessionDurationMs,
        ),
        timeline = timeline,
    )
}

private fun List<TimelineEntry>.currentNoveltyStreak(): Int {
    var streak = 0
    for (entry in asReversed()) {
        if (entry.duplicateOrdinal == 1) {
            streak += 1
        } else {
            break
        }
    }
    return streak
}
