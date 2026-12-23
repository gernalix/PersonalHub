package com.wordpulse.app.data

import android.util.Log
import com.gernalix.personalhub.core.database.PersonalHubDatabase

import androidx.room.withTransaction
import com.wordpulse.app.domain.CaptureWordPolicy
import com.wordpulse.app.domain.CorrectionMetrics
import com.wordpulse.app.domain.Levenshtein
import com.wordpulse.app.domain.PvtCalibrationSample
import com.wordpulse.app.domain.PvtSummary
import com.wordpulse.app.domain.SearchMode
import com.wordpulse.app.domain.SearchSort
import com.wordpulse.app.domain.TextNormalizer
import com.wordpulse.app.domain.TimelineEntry
import com.wordpulse.app.domain.TypingMetrics
import com.wordpulse.app.domain.TypingPerformanceSample
import com.wordpulse.app.domain.WordExplorer
import com.wordpulse.app.domain.WordLengthBand
import com.wordpulse.app.domain.WordSearchResult
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest

class WordRepository(
    private val database: PersonalHubDatabase,
    private val timeProvider: TimeProvider,
    private val idProvider: () -> String = { UUID.randomUUID().toString() },
) {
    private val dao = database.wordPulseDao()

    internal fun observeArchive(): Flow<List<WordArchiveRow>> = dao.observeArchive()
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    internal suspend fun sessionForEdit(id: String): WordSession? = dao.getSession(id)

    /** Change the session envelope, never the recorded samples or active-session ownership. */
    internal suspend fun editSessionTimes(original: WordSession, start: Long, end: Long?): SessionTimeEditResult = database.withTransaction {
        val current = dao.getSession(original.id) ?: return@withTransaction SessionTimeEditResult.Missing
        if (current != original) return@withTransaction SessionTimeEditResult.Changed
        if (start == current.startedAtUtcMs && end == current.endedAtUtcMs) return@withTransaction SessionTimeEditResult.Saved
        if ((end == null) != (current.endedAtUtcMs == null) || (end != null && end < start) ||
            (end == null && start > timeProvider.nowUtcMs())) {
            return@withTransaction SessionTimeEditResult.Invalid
        }
        fun outside(columns: List<String>): String = columns.joinToString(" OR ") {
            "($it < ?" + (if (end == null) ")" else " OR $it > ?)")
        }
        val words = listOf("created_at_utc_ms", "typing_started_at_utc_ms", "submitted_at_utc_ms")
        val corrections = listOf("submitted_at_utc_ms", "corrected_at_utc_ms")
        val args = mutableListOf<Any>(original.id)
        fun bounds(columns: List<String>) { columns.forEach { args += start; if (end != null) args += end } }
        bounds(words); args += original.id; bounds(corrections)
        val samplesOutside = database.openHelper.readableDatabase.query(
            "SELECT EXISTS(SELECT 1 FROM word_entries WHERE session_id=? AND (${outside(words)})) OR " +
                "EXISTS(SELECT 1 FROM correction_events WHERE session_id=? AND (${outside(corrections)}))",
            args.toTypedArray(),
        ).use { it.moveToFirst(); it.getInt(0) != 0 }
        if (samplesOutside) return@withTransaction SessionTimeEditResult.ExcludesSamples
        dao.updateSession(current.copy(startedAtUtcMs = start, endedAtUtcMs = end))
        SessionTimeEditResult.Saved
    }

    fun observeSessionSummaries(): Flow<List<SessionSummaryRow>> = dao.observeSessionSummaries()

    fun observeLatestPvtSummary(): Flow<PvtSummary?> =
        dao.observeLatestPvtResult().map { it?.toSummary() }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSearchResults(
        query: String,
        mode: SearchMode,
        sort: SearchSort,
        limit: Int = MAX_SEARCH_RESULTS,
        archive: Flow<List<WordArchiveRow>> = observeArchive(),
    ): Flow<List<WordSearchResult>> {
        val searchText = if (mode == SearchMode.Regex) query else TextNormalizer.normalize(query)
        if (searchText.isBlank() || mode in QUERY_BACKED_SEARCH_MODES) {
            return observeSearchLikeRows(
                pattern = searchText.toLikePattern(mode),
                sort = sort,
                limit = limit,
            ).distinctUntilChanged().map { rows -> rows.map { it.toSearchResult() } }
        }

        return archive.mapLatest { entries ->
            WordExplorer.search(
                entries = entries,
                query = query,
                mode = mode,
                sort = sort,
                limit = limit,
            )
        }.flowOn(Dispatchers.Default)
    }

    internal fun observeSessionTimeline(sessionId: String, limit: Int = MAX_TIMELINE_ROWS): Flow<List<TimelineEntry>> =
        dao.observeRecentTimelineRows(sessionId, limit)
            .distinctUntilChanged()
            .map(::buildTimelineEntries)
            .flowOn(Dispatchers.Default)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDashboardSnapshot(zoneId: ZoneId): Flow<DashboardSnapshot> {
        val wordCountsByDate = flow {
            while (true) {
                val nowUtcMs = timeProvider.nowUtcMs()
                val today = Instant.ofEpochMilli(nowUtcMs).atZone(zoneId).toLocalDate()
                val todayStart = today.atStartOfDay(zoneId).toInstant().toEpochMilli()
                val tomorrowStart = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                emit(Triple(todayStart, tomorrowStart, nowUtcMs - 7 * ONE_DAY_MS))
                delay(minOf(60_000L, tomorrowStart - nowUtcMs))
            }
        }.distinctUntilChanged().flatMapLatest { (todayStart, tomorrowStart, weekStart) ->
            dao.observeDashboardDateCounts(todayStart, tomorrowStart, weekStart)
                .map { counts -> DateCounts(todayStart, counts.todaysWords, counts.lastSevenDaysWords) }
        }

        return combine(
            dao.observeTotalWordCount(),
            dao.observeUniqueWordCount(),
            wordCountsByDate,
            dao.observeDashboardSession(),
        ) { total, unique, dates, session ->
            DashboardSnapshot(
                totalWords = total,
                uniqueWords = unique,
                todaysWords = dates.todayCount,
                lastSevenDaysWords = dates.weekCount,
                currentSessionWords = session?.wordCount ?: 0,
                currentSessionStartedAtUtcMs = session?.startedAtUtcMs,
                currentSessionLatestWordUtcMs = session?.latestWordAtUtcMs,
                dayStartUtcMs = dates.dayStartUtcMs,
                currentSessionId = session?.sessionId,
            )
        }
    }

    internal fun observeSessionCorrectionMetrics(sessionId: String): Flow<CorrectionMetrics> {
        val counts = combine(
            dao.observeTotalCorrectionCount(),
            dao.observeSessionCorrectionCount(sessionId),
            dao.observeTotalWordCount(),
            dao.observeSessionWordCount(sessionId),
        ) { totalCorrections, sessionCorrections, activeWords, sessionActiveWords ->
            CorrectionCounts(totalCorrections, sessionCorrections, activeWords, sessionActiveWords)
        }.distinctUntilChanged()
        val latencies = combine(
            dao.observeLastCorrectionLatencyMs(),
            dao.observeCorrectionLatenciesMs(),
        ) { lastLatency, allLatencies ->
            CorrectionLatencies(lastLatency, allLatencies)
        }
        return combine(counts, latencies) { correctionCounts, correctionLatencies ->
            CorrectionMetrics(
                totalCorrections = correctionCounts.totalCorrections,
                currentSessionCorrections = correctionCounts.sessionCorrections,
                correctionRatePercentage = correctionRate(
                    corrections = correctionCounts.totalCorrections,
                    activeWords = correctionCounts.activeWords,
                ),
                currentSessionCorrectionRatePercentage = correctionRate(
                    corrections = correctionCounts.sessionCorrections,
                    activeWords = correctionCounts.sessionActiveWords,
                ),
                lastCorrectionLatencyMs = correctionLatencies.lastLatencyMs,
                medianCorrectionLatencyMs = correctionLatencies.latenciesMs.medianOrNull(),
            )
        }
    }

    suspend fun ensureCurrentSession(): WordSession =
        database.withTransaction {
            ensureCurrentSessionInsideTransaction()
        }

    internal suspend fun currentCaptureSessionId(): String? =
        dao.getAppState()?.currentSessionId?.let { dao.getSession(it)?.id }

    suspend fun startNewSession(startedAtUtcMs: Long = timeProvider.nowUtcMs()): WordSession =
        database.withTransaction {
            createSessionInsideTransaction(endPrevious = true, startedAtUtcMs = startedAtUtcMs)
        }

    suspend fun submitWord(
        rawWord: String,
        requestedSessionId: String?,
        typingMetrics: TypingMetrics? = null,
    ): SubmissionResult {
        require(CaptureWordPolicy.isValidWord(rawWord)) {
            "Captured words must match [a-z]+"
        }
        require(typingMetrics == null || typingMetrics.finalCharacterCount == rawWord.length) {
            "Typing metrics must describe the submitted word"
        }

        return database.withTransaction {
            val submittedAtUtcMs = typingMetrics?.submittedAtUtcMs ?: timeProvider.nowUtcMs()
            val session = if (requestedSessionId != null) {
                checkNotNull(dao.getSession(requestedSessionId)) { "Requested capture session no longer exists" }
            } else {
                ensureCurrentSessionInsideTransaction(typingMetrics?.typingStartedAtUtcMs ?: submittedAtUtcMs)
            }
            val duplicateHistory = dao.getDuplicateHistory(rawWord)
            val entry = WordEntry(
                originalWord = rawWord,
                normalizedWord = rawWord,
                createdAtUtcMs = submittedAtUtcMs,
                sessionId = session.id,
                capturePolicyVersion = CaptureWordPolicy.VERSION,
                typingStartedAtUtcMs = typingMetrics?.typingStartedAtUtcMs,
                submittedAtUtcMs = submittedAtUtcMs,
                typingDurationMs = typingMetrics?.typingDurationMs,
                finalCharacterCount = typingMetrics?.finalCharacterCount ?: rawWord.length,
                insertedCharacterCount = typingMetrics?.insertedCharacterCount,
                deletedCharacterCount = typingMetrics?.deletedCharacterCount,
                replacementCount = typingMetrics?.replacementCount,
                correctionActionCount = typingMetrics?.correctionActionCount,
                longestInterKeyPauseMs = typingMetrics?.longestInterKeyPauseMs,
                meanInterKeyIntervalMs = typingMetrics?.meanInterKeyIntervalMs,
                interKeyIntervalVariabilityMs = typingMetrics?.interKeyIntervalVariabilityMs,
                invalidInputAttemptCount = typingMetrics?.invalidInputAttemptCount,
                medianInterKeyIntervalMs = typingMetrics?.medianInterKeyIntervalMs,
                p95InterKeyIntervalMs = typingMetrics?.p95InterKeyIntervalMs,
                interKeyIntervalCoefficientOfVariation = typingMetrics?.interKeyIntervalCoefficientOfVariation,
                microPauseCount = typingMetrics?.microPauseCount,
                lastEditToSubmitMs = typingMetrics?.lastEditToSubmitMs,
            )
            val insertedId = dao.insertWord(entry)
            SubmissionResult(
                insertedEntryId = insertedId,
                originalWord = rawWord,
                normalizedWord = rawWord,
                sessionId = session.id,
                submittedAtUtcMs = submittedAtUtcMs,
                previousOccurrences = duplicateHistory.previousOccurrences,
                totalOccurrences = duplicateHistory.previousOccurrences + 1,
                previousOccurrenceUtcMs = duplicateHistory.previousOccurrenceUtcMs,
                typingMetrics = typingMetrics,
            )
        }
    }

    suspend fun getTypingBaselineSamples(
        excludedEntryId: Long,
        excludedSessionId: String,
        finalCharacterCount: Int,
        limit: Int = MAX_TYPING_BASELINE_SAMPLES,
    ): List<TypingPerformanceSample> {
        val (minimumLength, maximumLength) = when (WordLengthBand.fromLength(finalCharacterCount)) {
            WordLengthBand.Short -> 1 to 4
            WordLengthBand.Medium -> 5 to 8
            WordLengthBand.Long -> 9 to Int.MAX_VALUE
        }
        return dao.getRecentTypingPerformanceRows(
            excludedEntryId = excludedEntryId,
            excludedSessionId = excludedSessionId,
            minimumLength = minimumLength,
            maximumLength = maximumLength,
            limit = limit,
        ).mapNotNull(TypingPerformanceRow::toPerformanceSample)
    }

    suspend fun getSessionTypingSamples(
        sessionId: String,
        excludedEntryId: Long,
        limit: Int = MAX_SESSION_TYPING_SAMPLES,
    ): List<TypingPerformanceSample> =
        dao.getSessionTypingPerformanceRows(
            sessionId = sessionId,
            excludedEntryId = excludedEntryId,
            limit = limit,
        ).mapNotNull(TypingPerformanceRow::toPerformanceSample)

    suspend fun getPvtCalibrationSamples(limit: Int = MAX_PVT_CALIBRATION_SAMPLES): List<PvtCalibrationSample> =
        dao.getRecentPvtResults(limit).mapNotNull(PvtResultEntity::toCalibrationSample)

    suspend fun savePvtResult(result: PvtResultEntity): Long = dao.insertPvtResult(result)

    suspend fun saveFatigueScore(entryId: Long, score: Int?) {
        require(score == null || score in 0..100)
        check(dao.updateFatigueScore(entryId, score) == 1) { "Fatigue target disappeared" }
    }

    suspend fun deleteAllData(startedAtUtcMs: Long = timeProvider.nowUtcMs()): WordSession {
        val (created, formerSessionIds) = database.withTransaction {
            val formerSessionIds = dao.getSessions().map { it.id }
            dao.deleteCorrectionEvents()
            dao.deletePvtResults()
            dao.deleteWords()
            dao.deleteSessions()
            dao.deleteAppState()
            createSessionInsideTransaction(endPrevious = false, startedAtUtcMs = startedAtUtcMs) to formerSessionIds
        }
        formerSessionIds.filter { it != created.id }.forEach {
            try {
                com.gernalix.personalhub.core.hubcontext.HubContextRuntime.canonicalDeletedIfInitialized(
                    com.gernalix.personalhub.contracts.database.HubEntityRef("wordpulse", "word_session", it),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("WordPulse", "Deleted session reconciliation failed: ${error.javaClass.simpleName}")
            }
        }
        return created
    }

    suspend fun correctSubmittedWord(
        wordEntryId: Long,
        originalWord: String,
        normalizedWord: String,
        sessionId: String,
        submittedAtUtcMs: Long,
        actionType: String = CORRECTION_ACTION_EDIT,
    ): CorrectionEvent? =
        database.withTransaction {
            val entry = dao.getWordById(wordEntryId) ?: return@withTransaction null
            if (
                entry.originalWord != originalWord ||
                entry.normalizedWord != normalizedWord ||
                entry.sessionId != sessionId ||
                entry.createdAtUtcMs != submittedAtUtcMs
            ) {
                return@withTransaction null
            }

            val correctedAtUtcMs = timeProvider.nowUtcMs()
            val event = CorrectionEvent(
                originalWordEntryId = entry.id,
                originalWord = entry.originalWord,
                normalizedWord = entry.normalizedWord,
                sessionId = entry.sessionId,
                submittedAtUtcMs = entry.createdAtUtcMs,
                correctedAtUtcMs = correctedAtUtcMs,
                correctionLatencyMs = (correctedAtUtcMs - entry.createdAtUtcMs).coerceAtLeast(0L),
                actionType = actionType,
            )
            val eventId = dao.insertCorrectionEvent(event)
            if (dao.deleteWordById(wordEntryId) == 0) {
                error("Correction target disappeared during transaction")
            }
            event.copy(id = eventId)
        }

    private suspend fun createSessionInsideTransaction(endPrevious: Boolean, startedAtUtcMs: Long): WordSession {
        if (endPrevious) {
            val previousSession = dao.getAppState()?.currentSessionId?.let { dao.getSession(it) }
            if (previousSession != null && previousSession.endedAtUtcMs == null) {
                dao.updateSession(previousSession.copy(endedAtUtcMs = startedAtUtcMs))
            }
        }

        val session = WordSession(
            id = idProvider(),
            startedAtUtcMs = startedAtUtcMs,
        )
        dao.insertSession(session)
        dao.upsertAppState(AppStateEntity(currentSessionId = session.id))
        return session
    }

    private suspend fun ensureCurrentSessionInsideTransaction(startedAtUtcMs: Long = timeProvider.nowUtcMs()): WordSession {
        val stateSession = dao.getAppState()?.currentSessionId?.let { dao.getSession(it) }
        if (stateSession != null) return stateSession

        val latestSession = dao.getLatestSession()
        if (latestSession != null) {
            dao.upsertAppState(AppStateEntity(currentSessionId = latestSession.id))
            return latestSession
        }

        return createSessionInsideTransaction(endPrevious = false, startedAtUtcMs = startedAtUtcMs)
    }

    private data class DateCounts(val dayStartUtcMs: Long, val todayCount: Int, val weekCount: Int)

    private data class CorrectionCounts(
        val totalCorrections: Int,
        val sessionCorrections: Int,
        val activeWords: Int,
        val sessionActiveWords: Int,
    )

    private data class CorrectionLatencies(
        val lastLatencyMs: Long?,
        val latenciesMs: List<Long>,
    )

    private fun buildTimelineEntries(rows: List<TimelineEntryRow>): List<TimelineEntry> =
        rows.mapIndexed { index, row ->
            val previous = rows.getOrNull(index - 1)
            val editDistance = previous?.let {
                Levenshtein.distance(it.normalizedWord, row.normalizedWord)
            }
            TimelineEntry(
                id = row.id,
                originalWord = row.originalWord,
                normalizedWord = row.normalizedWord,
                createdAtUtcMs = row.createdAtUtcMs,
                elapsedSincePreviousMs = previous?.let { row.createdAtUtcMs - it.createdAtUtcMs },
                wordLength = row.originalWord.length,
                duplicateOrdinal = row.duplicateOrdinal,
                similarityToPrevious = if (previous != null && editDistance != null) {
                    Levenshtein.similarity(previous.normalizedWord, row.normalizedWord, editDistance)
                } else null,
                editDistanceToPrevious = editDistance,
            )
        }

    private fun observeSearchLikeRows(
        pattern: String,
        sort: SearchSort,
        limit: Int,
    ): Flow<List<SearchResultRow>> =
        when (sort) {
            SearchSort.Frequency -> dao.observeSearchLikeByFrequency(pattern, limit)
            SearchSort.Recency -> dao.observeSearchLikeByRecency(pattern, limit)
            SearchSort.Alphabetical -> dao.observeSearchLikeAlphabetically(pattern, limit)
            SearchSort.Length -> dao.observeSearchLikeByLength(pattern, limit)
        }

    private fun String.toLikePattern(mode: SearchMode): String {
        val escaped = escapeLikePattern()
        return when (mode) {
            SearchMode.Prefix -> "$escaped%"
            SearchMode.Suffix -> "%$escaped"
            SearchMode.Substring,
            SearchMode.Fuzzy,
            SearchMode.Similar,
            SearchMode.Regex -> "%$escaped%"
        }
    }

    private fun String.escapeLikePattern(): String =
        replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

    private fun SearchResultRow.toSearchResult(): WordSearchResult =
        WordSearchResult(
            normalizedWord = normalizedWord,
            sampleOriginalWord = sampleOriginalWord,
            occurrences = occurrences,
            latestOccurrenceUtcMs = latestOccurrenceUtcMs,
            length = length,
        )

    private fun correctionRate(corrections: Int, activeWords: Int): Double {
        val attemptedSubmissions = activeWords + corrections
        return if (attemptedSubmissions == 0) {
            0.0
        } else {
            corrections.toDouble() / attemptedSubmissions.toDouble() * 100.0
        }
    }

    private fun List<Long>.medianOrNull(): Double? {
        if (isEmpty()) return null
        return if (size % 2 == 0) {
            (this[size / 2 - 1] + this[size / 2]).toDouble() / 2.0
        } else {
            this[size / 2].toDouble()
        }
    }

    private companion object {
        const val CORRECTION_ACTION_EDIT = "edit"
        const val ONE_DAY_MS = 86_400_000L
        const val MAX_TIMELINE_ROWS = 500
        const val MAX_SEARCH_RESULTS = 100
        const val MAX_TYPING_BASELINE_SAMPLES = 300
        const val MAX_SESSION_TYPING_SAMPLES = 60
        const val MAX_PVT_CALIBRATION_SAMPLES = 50
        val QUERY_BACKED_SEARCH_MODES = setOf(
            SearchMode.Substring,
            SearchMode.Prefix,
            SearchMode.Suffix,
        )
    }
}
