package com.wordpulse.app.ui

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wordpulse.app.data.HealthConnectAvailability
import com.wordpulse.app.data.NoSleepContextSource
import com.wordpulse.app.data.PvtResultEntity
import com.wordpulse.app.data.SleepContextSource
import com.wordpulse.app.data.SleepIntegrationState
import com.wordpulse.app.data.SubmissionResult
import com.wordpulse.app.data.TimeProvider
import com.wordpulse.app.data.WordRepository
import com.wordpulse.app.domain.CaptureTextValue
import com.wordpulse.app.domain.CaptureWordPolicy
import com.wordpulse.app.domain.DuplicateAlertInput
import com.wordpulse.app.domain.NotificationCoordinator
import com.wordpulse.app.domain.PvtSaveState
import com.wordpulse.app.domain.PvtTestState
import com.wordpulse.app.domain.SearchMode
import com.wordpulse.app.domain.SearchSort
import com.wordpulse.app.domain.TypingAlert
import com.wordpulse.app.domain.TypingAlertAction
import com.wordpulse.app.domain.TypingAnomalyDetector
import com.wordpulse.app.domain.TypingInsightFormatter
import com.wordpulse.app.domain.TypingMetrics
import com.wordpulse.app.domain.TypingPerformanceEvaluation
import com.wordpulse.app.domain.TypingPerformanceSample
import com.wordpulse.app.domain.TypingSessionTracker
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class CorrectableSubmission(
    val submissionId: Long,
    val wordEntryId: Long,
    val originalWord: String,
    val normalizedWord: String,
    val sessionId: String,
    val submittedAtUtcMs: Long,
    val correctionToken: Long,
)

internal data class CorrectionDraft(val token: Long, val word: String)

internal data class PendingSubmission(
    val id: Long,
    val word: String,
    val typingMetrics: TypingMetrics,
    val sessionId: String? = null,
)

private sealed interface CaptureCommand {
    data class Save(val submission: PendingSubmission) : CaptureCommand
    data class SavePvt(val result: PvtResultEntity) : CaptureCommand
    data class Correct(
        val submission: CorrectableSubmission,
        val alertId: Long?,
        val fieldRevision: Long,
    ) : CaptureCommand
    data class StartSession(val atUtcMs: Long) : CaptureCommand
    data class DeleteData(val throughSubmissionId: Long, val atUtcMs: Long) : CaptureCommand
}

class WordPulseViewModel(
    private val repository: WordRepository,
    private val timeProvider: TimeProvider,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val sleepContextSource: SleepContextSource = NoSleepContextSource,
) : ViewModel() {
    private var captureFieldValue = CaptureTextValue()
    private val captureFieldEmpty = mutableStateOf(true)
    private var applyCaptureValue: ((CaptureTextValue) -> Unit)? = null
    private var captureFieldRevision = 0L
    private val searchRequest = MutableStateFlow(WordSearchRequest())
    private val detailRequest = MutableStateFlow<WordDetailRequest?>(null)
    private val captureCommands = Channel<CaptureCommand>(capacity = Channel.UNLIMITED)
    private val mutableFailedSubmissions = MutableStateFlow<List<PendingSubmission>>(emptyList())
    private val mutableCorrectionDrafts = MutableStateFlow<List<CorrectionDraft>>(emptyList())
    private val queuedCorrections = mutableSetOf<Long>()
    private var nextSubmissionId = 0L
    private var deletedThroughSubmissionId = 0L
    private val mutableEvents = MutableSharedFlow<WordPulseEvent>(extraBufferCapacity = 8)
    private val mutableTypingAlert = MutableStateFlow<TypingAlert?>(null)
    private val mutableLatestPerformance = MutableStateFlow<TypingPerformanceEvaluation?>(null)
    private val mutableSleepIntegration = MutableStateFlow(SleepIntegrationState())
    private var sleepRefreshJob: Job? = null
    private val mutablePvtTest = MutableStateFlow(PvtTestState())
    private val typingSessionTracker = TypingSessionTracker(timeProvider)
    private val typingAnomalyDetector = TypingAnomalyDetector()
    private val notificationCoordinator = NotificationCoordinator(
        formatter = TypingInsightFormatter(zoneId),
    )
    private var latestCorrectableSubmission: CorrectableSubmission? = null
    private var nextCorrectionToken = 0L

    private var pvtJob: Job? = null
    private var pendingPvtResult: PvtResultEntity? = null
    private var pvtStimulusAtElapsedMs: Long? = null
    private var pvtPendingResponse: CompletableDeferred<Long>? = null
    private val pvtReactionTimesMs = mutableListOf<Long>()
    private var pvtTrialCount = 0
    private var pvtLapseCount = 0
    private var pvtFalseStartCount = 0

    private val archive = repository.observeArchive()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), replay = 1)

    private val sessions = repository.observeSessionSummaries()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val dashboardSnapshot = repository.observeDashboardSnapshot(zoneId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.wordpulse.app.data.DashboardSnapshot())

    internal val captureDraft: CaptureTextValue get() = captureFieldValue
    internal val isCaptureFieldEmpty: State<Boolean> = captureFieldEmpty
    internal val failedSubmissions = mutableFailedSubmissions.asStateFlow()
    internal val correctionDrafts = mutableCorrectionDrafts.asStateFlow()
    val typingAlertState = mutableTypingAlert.asStateFlow()
    val latestPerformanceState = mutableLatestPerformance.asStateFlow()
    val sleepIntegrationState = mutableSleepIntegration.asStateFlow()
    val pvtTestState = mutablePvtTest.asStateFlow()
    val healthConnectPermissions: Set<String>
        get() = sleepContextSource.requiredPermissions
    val latestPvtSummary = repository.observeLatestPvtSummary()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val events = mutableEvents.asSharedFlow()

    val uiState = WordPulseUiStatePipeline(
        timeProvider = timeProvider,
        zoneId = zoneId,
    ).create(
        searchRequest = searchRequest,
        detailRequest = detailRequest,
        entries = archive,
        sessions = sessions,
        dashboardSnapshot = dashboardSnapshot,
        correctionMetricsFor = repository::observeSessionCorrectionMetrics,
        timelineFor = { sessionId -> repository.observeSessionTimeline(sessionId) },
        searchResultsFor = { request ->
            repository.observeSearchResults(
                query = request.query,
                mode = request.mode,
                sort = request.sort,
                archive = archive,
            )
        },
    ).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        WordPulseUiState(),
    )

    init {
        refreshSleepContext()
        viewModelScope.launch {
            updateCaptureSession("Cannot open session") { repository.ensureCurrentSession() }
            for (command in captureCommands) {
                when (command) {
                    is CaptureCommand.Save -> saveSubmission(command.submission)
                    is CaptureCommand.SavePvt -> savePvtResult(command.result)
                    is CaptureCommand.Correct -> correctSubmission(command)
                    is CaptureCommand.StartSession -> updateCaptureSession("Could not start a session") {
                        repository.startNewSession(command.atUtcMs)
                        mutableEvents.tryEmit(WordPulseEvent("New session started"))
                        refreshSleepContext()
                    }
                    is CaptureCommand.DeleteData -> updateCaptureSession("Could not delete WordPulse data") {
                        repository.deleteAllData(command.atUtcMs)
                        deletedThroughSubmissionId = command.throughSubmissionId
                        mutableFailedSubmissions.value = mutableFailedSubmissions.value.filter { it.id > deletedThroughSubmissionId }
                        mutableCorrectionDrafts.value = emptyList()
                        latestCorrectableSubmission = null
                        mutableLatestPerformance.value = null
                        mutableTypingAlert.value?.let { dismissTypingAlert(it.id) }
                        mutableEvents.tryEmit(WordPulseEvent("All local data deleted"))
                    }
                }
            }
        }
    }

    private suspend fun updateCaptureSession(errorMessage: String, operation: suspend () -> Unit) {
        try {
            operation()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("WordPulse", "Capture session change failed: ${error.javaClass.simpleName}")
            notificationCoordinator.onError(errorMessage)?.let { mutableTypingAlert.value = it }
        }
    }

    private suspend fun saveSubmission(submission: PendingSubmission) {
        if (submission.id <= deletedThroughSubmissionId) return
        var attempt = submission
        val result = try {
            if (attempt.sessionId == null) attempt = attempt.copy(sessionId = repository.currentCaptureSessionId())
            repository.submitWord(attempt.word, attempt.sessionId, attempt.typingMetrics)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("WordPulse", "Word save failed: ${error.javaClass.simpleName}")
            mutableFailedSubmissions.value += attempt
            return
        }
        val token = ++nextCorrectionToken
        latestCorrectableSubmission = CorrectableSubmission(
            submissionId = submission.id,
            wordEntryId = result.insertedEntryId,
            originalWord = result.originalWord,
            normalizedWord = result.normalizedWord,
            sessionId = result.sessionId,
            submittedAtUtcMs = result.submittedAtUtcMs,
            correctionToken = token,
        )
        publishSubmissionAlert(result, token)
    }

    fun onCaptureValueChanged(value: CaptureTextValue) {
        if (value == captureFieldValue) return
        if (!CaptureWordPolicy.isValidFieldText(value.text)) {
            // Rejected input is not a new draft and must never replace a useful alert.
            typingSessionTracker.recordInvalidInputAttempt()
            return
        }
        captureFieldRevision += 1
        typingSessionTracker.recordAcceptedTransition(value)
        updateCaptureDraft(value)
    }

    fun submitCurrent() {
        val field = captureFieldValue
        val metrics = typingSessionTracker.submit()
        if (metrics != null) {
            val command = CaptureCommand.Save(PendingSubmission(++nextSubmissionId, field.text, metrics))
            if (captureCommands.trySend(command).isFailure) {
                typingSessionTracker.restoreWithoutTracking(field)
                return
            }
        }
        setCaptureField(CaptureTextValue())
    }

    internal fun retryFailedSubmission(id: Long) {
        val submission = mutableFailedSubmissions.value.firstOrNull { it.id == id } ?: return
        discardFailedSubmission(id)
        if (captureCommands.trySend(CaptureCommand.Save(submission)).isFailure) {
            mutableFailedSubmissions.value += submission
        }
    }

    internal fun discardFailedSubmission(id: Long) {
        mutableFailedSubmissions.value = mutableFailedSubmissions.value.filterNot { it.id == id }
    }

    fun clearInput() {
        typingSessionTracker.reset()
        setCaptureField(CaptureTextValue())
    }

    internal fun bindCaptureField(applyValue: (CaptureTextValue) -> Unit): () -> Unit {
        applyCaptureValue = applyValue
        applyValue(captureFieldValue)
        return {
            if (applyCaptureValue === applyValue) applyCaptureValue = null
        }
    }

    private fun setCaptureField(value: CaptureTextValue) {
        updateCaptureDraft(value)
        captureFieldRevision += 1
        // Clear or restore the native buffer before the next IME command can arrive.
        applyCaptureValue?.invoke(value)
    }

    private fun updateCaptureDraft(value: CaptureTextValue) {
        val wasEmpty = captureFieldValue.text.isEmpty()
        captureFieldValue = value
        val isEmpty = value.text.isEmpty()
        if (wasEmpty != isEmpty) captureFieldEmpty.value = isEmpty
    }

    internal fun resumeCorrectionDraft(token: Long) {
        if (captureFieldValue.text.isNotEmpty()) return
        val draft = mutableCorrectionDrafts.value.firstOrNull { it.token == token } ?: return
        restoreCorrection(draft.word)
        discardCorrectionDraft(token)
    }

    internal fun discardCorrectionDraft(token: Long) {
        mutableCorrectionDrafts.value = mutableCorrectionDrafts.value.filterNot { it.token == token }
    }

    private fun restoreCorrection(word: String) {
        val restored = CaptureTextValue(word)
        typingSessionTracker.restoreWithoutTracking(restored)
        setCaptureField(restored)
    }

    internal suspend fun sessionForEdit(id: String) = repository.sessionForEdit(id)

    internal suspend fun editSessionTimes(original: com.wordpulse.app.data.WordSession, start: Long, end: Long?) =
        repository.editSessionTimes(original, start, end)

    fun startNewSession() {
        clearInput()
        captureCommands.trySend(CaptureCommand.StartSession(timeProvider.nowUtcMs()))
    }

    fun deleteAllData() {
        clearInput()
        cancelPvtTest()
        captureCommands.trySend(CaptureCommand.DeleteData(nextSubmissionId, timeProvider.nowUtcMs()))
    }

    fun onSearchChanged(value: String) {
        searchRequest.update { current ->
            if (current.query == value) current else WordSearchRequest(query = value, mode = current.mode, sort = current.sort)
        }
    }

    fun onSearchModeChanged(value: SearchMode) {
        searchRequest.update { current ->
            if (current.mode == value) current else WordSearchRequest(query = current.query, mode = value, sort = current.sort)
        }
    }

    fun onSearchSortChanged(value: SearchSort) {
        searchRequest.update { current ->
            if (current.sort == value) current else WordSearchRequest(query = current.query, mode = current.mode, sort = value)
        }
    }

    fun selectWord(normalizedWord: String) {
        detailRequest.value = WordDetailRequest(normalizedWord)
    }

    fun clearSelectedWord() {
        detailRequest.value = null
    }

    fun onTypingAlertAction(action: TypingAlertAction) {
        when (action) {
            is TypingAlertAction.EditSubmission -> queueCorrection(action)
        }
    }

    fun dismissTypingAlert(alertId: Long) {
        notificationCoordinator.dismiss(alertId)
        if (mutableTypingAlert.value?.id == alertId) {
            mutableTypingAlert.value = null
        }
    }

    fun onHealthConnectPermissionsResult(grantedPermissions: Set<String>) {
        val granted = healthConnectPermissions.isNotEmpty() &&
            grantedPermissions.containsAll(healthConnectPermissions)
        sleepRefreshJob?.cancel()
        mutableSleepIntegration.value = mutableSleepIntegration.value.copy(
            permissionGranted = granted,
            sleepContext = if (granted) mutableSleepIntegration.value.sleepContext else null,
            error = null,
        )
        if (granted) refreshSleepContext()
    }

    fun refreshSleepContext() {
        sleepRefreshJob?.cancel()
        sleepRefreshJob = viewModelScope.launch {
            // withContext discards a returned result when this request was superseded,
            // even if the provider could not interrupt its in-flight read.
            mutableSleepIntegration.value = withContext(Dispatchers.IO) { loadSleepIntegration() }
        }
    }

    fun startPvtTest() {
        if (mutablePvtTest.value.active || pendingPvtResult != null) return
        pvtJob?.cancel()
        pvtReactionTimesMs.clear()
        pvtTrialCount = 0
        pvtLapseCount = 0
        pvtFalseStartCount = 0
        pvtPendingResponse = null
        pvtStimulusAtElapsedMs = null
        val startedAt = timeProvider.nowUtcMs()
        val startElapsed = SystemClock.elapsedRealtime()
        val deadline = startElapsed + PVT_DURATION_MS
        mutablePvtTest.value = PvtTestState(
            active = true,
            startedAtUtcMs = startedAt,
            endsAtUtcMs = startedAt + PVT_DURATION_MS,
        )
        pvtJob = viewModelScope.launch {
            while (true) {
                val maxForeperiod = (deadline - SystemClock.elapsedRealtime() - PVT_RESPONSE_TIMEOUT_MS)
                    .coerceAtMost(PVT_MAX_FOREPERIOD_MS)
                if (maxForeperiod < PVT_MIN_FOREPERIOD_MS) break
                delay(Random.nextLong(PVT_MIN_FOREPERIOD_MS, maxForeperiod + 1))
                val stimulusAt = SystemClock.elapsedRealtime()
                if (deadline - stimulusAt < PVT_RESPONSE_TIMEOUT_MS) break

                val response = CompletableDeferred<Long>()
                pvtPendingResponse = response
                pvtStimulusAtElapsedMs = stimulusAt
                updatePvtState(stimulusVisible = true)
                val reactionTime = withTimeoutOrNull(PVT_RESPONSE_TIMEOUT_MS) {
                    response.await()
                }
                pvtTrialCount += 1
                if (reactionTime == null) {
                    pvtLapseCount += 1
                } else {
                    pvtReactionTimesMs += reactionTime
                    if (reactionTime >= PVT_LAPSE_THRESHOLD_MS) pvtLapseCount += 1
                }
                pvtPendingResponse = null
                pvtStimulusAtElapsedMs = null
                updatePvtState(stimulusVisible = false)
            }
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            completePvtTest(startedAt, SystemClock.elapsedRealtime() - startElapsed)
        }
    }

    fun onPvtTap() {
        if (!mutablePvtTest.value.active) return
        val stimulusAt = pvtStimulusAtElapsedMs
        val response = pvtPendingResponse
        if (stimulusAt != null && response != null) {
            if (!response.isCompleted) {
                val elapsed = SystemClock.elapsedRealtime() - stimulusAt
                if (elapsed < PVT_RESPONSE_TIMEOUT_MS) response.complete(elapsed)
            }
        } else {
            pvtFalseStartCount += 1
            updatePvtState(stimulusVisible = false)
        }
    }

    fun cancelPvtTest() {
        pvtJob?.cancel()
        pvtJob = null
        pendingPvtResult = null
        pvtPendingResponse?.cancel()
        pvtPendingResponse = null
        pvtStimulusAtElapsedMs = null
        pvtReactionTimesMs.clear()
        pvtTrialCount = 0
        pvtLapseCount = 0
        pvtFalseStartCount = 0
        mutablePvtTest.value = PvtTestState()
    }


    fun notify(message: String) {
        mutableEvents.tryEmit(WordPulseEvent(message))
    }

    override fun onCleared() {
        captureCommands.cancel()
        pvtJob?.cancel()
    }

    private suspend fun loadSleepIntegration(): SleepIntegrationState {
        var availability = HealthConnectAvailability.Unavailable
        return try {
            availability = sleepContextSource.availability()
            if (availability != HealthConnectAvailability.Available) return SleepIntegrationState(availability = availability)
            val granted = sleepContextSource.hasPermissions()
            val context = if (granted) {
                sleepContextSource.readSleepContext(timeProvider.nowUtcMs())
            } else {
                null
            }
            SleepIntegrationState(
                availability = availability,
                permissionGranted = granted,
                sleepContext = context,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            SleepIntegrationState(
                availability = availability,
                permissionGranted = false,
                error = error.message ?: error::class.java.simpleName,
            )
        }
    }

    private fun queueCorrection(action: TypingAlertAction.EditSubmission) {
        val submission = latestCorrectableSubmission ?: return
        if (submission.wordEntryId != action.insertedEntryId || submission.correctionToken != action.correctionToken) return
        if (!queuedCorrections.add(submission.correctionToken)) return
        val alertId = mutableTypingAlert.value?.takeIf { it.action == action }?.id
        val command = CaptureCommand.Correct(submission, alertId, captureFieldRevision)
        if (captureCommands.trySend(command).isFailure) queuedCorrections.remove(submission.correctionToken)
    }

    private suspend fun correctSubmission(command: CaptureCommand.Correct) {
        val submission = command.submission
        try {
            if (submission.submissionId <= deletedThroughSubmissionId) return
            val event = repository.correctSubmittedWord(
                wordEntryId = submission.wordEntryId,
                originalWord = submission.originalWord,
                normalizedWord = submission.normalizedWord,
                sessionId = submission.sessionId,
                submittedAtUtcMs = submission.submittedAtUtcMs,
            )
            if (event == null) {
                showCorrectionFailure(submission, retryable = false)
                return
            }
            if (latestCorrectableSubmission?.correctionToken == submission.correctionToken) {
                latestCorrectableSubmission = null
            }
            if (captureFieldRevision == command.fieldRevision && captureFieldValue.text.isEmpty()) {
                restoreCorrection(submission.originalWord)
            } else {
                mutableCorrectionDrafts.value += CorrectionDraft(submission.correctionToken, submission.originalWord)
            }
            command.alertId?.let(::dismissTypingAlert)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("WordPulse", "Word correction failed: ${error.javaClass.simpleName}")
            showCorrectionFailure(submission, retryable = true)
        } finally {
            queuedCorrections.remove(submission.correctionToken)
        }
    }

    private fun showCorrectionFailure(submission: CorrectableSubmission, retryable: Boolean) {
        val message = "Could not edit saved word"
        if (latestCorrectableSubmission?.correctionToken != submission.correctionToken) {
            mutableEvents.tryEmit(WordPulseEvent(message))
            return
        }
        val retry = if (retryable) {
            TypingAlertAction.EditSubmission(submission.wordEntryId, submission.correctionToken)
        } else {
            latestCorrectableSubmission = null
            null
        }
        notificationCoordinator.onError(message, retry)?.let { mutableTypingAlert.value = it }
    }

    private suspend fun publishSubmissionAlert(
        result: SubmissionResult,
        correctionToken: Long,
    ) {
        val evaluation = try {
            evaluateSavedWord(result)?.also { performance ->
                performance.fatigueScore?.let { repository.saveFatigueScore(result.insertedEntryId, it) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The word has already been committed. Metric failures must never send it back for retry.
            Log.w("WordPulse", "Saved word metrics unavailable: ${error.javaClass.simpleName}")
            null
        }
        mutableLatestPerformance.value = evaluation
        val editAction = TypingAlertAction.EditSubmission(result.insertedEntryId, correctionToken)
        val duplicate = result.previousOccurrenceUtcMs?.takeIf { result.wasDuplicate }?.let { previous ->
            DuplicateAlertInput(result.totalOccurrences, previous, result.insertedEntryId, correctionToken)
        }
        notificationCoordinator.onSubmission(
            duplicate = duplicate,
            evaluation = evaluation,
            successMessage = "Salvata: ${result.originalWord}",
            editAction = editAction,
        )?.let { mutableTypingAlert.value = it }
    }

    private suspend fun evaluateSavedWord(result: SubmissionResult): TypingPerformanceEvaluation? {
        val metrics = result.typingMetrics ?: return null
        return withContext(Dispatchers.Default) {
            val current = TypingPerformanceSample.fromMetrics(result.insertedEntryId, metrics)
            val history = repository.getTypingBaselineSamples(
                excludedEntryId = result.insertedEntryId,
                excludedSessionId = result.sessionId,
                finalCharacterCount = metrics.finalCharacterCount,
            )
            val sessionHistory = repository.getSessionTypingSamples(
                sessionId = result.sessionId,
                excludedEntryId = result.insertedEntryId,
            )
            val calibration = repository.getPvtCalibrationSamples()
            typingAnomalyDetector.evaluate(
                current = current,
                history = history,
                sessionHistory = sessionHistory,
                sleepContext = mutableSleepIntegration.value.sleepContext,
                pvtCalibrationSamples = calibration,
                zoneId = zoneId,
            )
        }
    }

    private fun updatePvtState(stimulusVisible: Boolean) {
        val sorted = pvtReactionTimesMs.sorted()
        mutablePvtTest.value = mutablePvtTest.value.copy(
            stimulusVisible = stimulusVisible,
            trialsCompleted = pvtTrialCount,
            medianReactionTimeMs = percentile(sorted, 0.50),
            p90ReactionTimeMs = percentile(sorted, 0.90),
            lapseCount = pvtLapseCount,
            falseStartCount = pvtFalseStartCount,
        )
    }

    private fun completePvtTest(startedAtUtcMs: Long, durationMs: Long) {
        val completedAtUtcMs = startedAtUtcMs + durationMs
        val sorted = pvtReactionTimesMs.sorted()
        val evaluation = mutableLatestPerformance.value
        val result = PvtResultEntity(
            startedAtUtcMs = startedAtUtcMs,
            completedAtUtcMs = completedAtUtcMs,
            durationMs = durationMs,
            trialCount = pvtTrialCount,
            medianReactionTimeMs = percentile(sorted, 0.50),
            p90ReactionTimeMs = percentile(sorted, 0.90),
            lapseCount = pvtLapseCount,
            falseStartCount = pvtFalseStartCount,
            pairedFatigueScore = evaluation?.rawFatigueScore,
            speedDomainScore = evaluation?.domains?.speed,
            rhythmDomainScore = evaluation?.domains?.rhythm,
            controlDomainScore = evaluation?.domains?.control,
            sessionDriftDomainScore = evaluation?.domains?.sessionDrift,
            sleepContextDomainScore = evaluation?.domains?.sleepContext,
            hoursAwake = evaluation?.context?.hoursAwake,
        )
        pendingPvtResult = result
        mutablePvtTest.value = PvtTestState(
            active = false,
            startedAtUtcMs = startedAtUtcMs,
            endsAtUtcMs = completedAtUtcMs,
            trialsCompleted = result.trialCount,
            medianReactionTimeMs = result.medianReactionTimeMs,
            p90ReactionTimeMs = result.p90ReactionTimeMs,
            lapseCount = result.lapseCount,
            falseStartCount = result.falseStartCount,
        )
        pvtJob = null
        pvtPendingResponse = null
        pvtStimulusAtElapsedMs = null
        retryPvtSave()
    }

    internal fun retryPvtSave() {
        val result = pendingPvtResult ?: return
        if (mutablePvtTest.value.saveState == PvtSaveState.Saving) return
        mutablePvtTest.value = mutablePvtTest.value.copy(saveState = PvtSaveState.Saving)
        if (captureCommands.trySend(CaptureCommand.SavePvt(result)).isFailure) {
            mutablePvtTest.value = mutablePvtTest.value.copy(saveState = PvtSaveState.Failed)
        }
    }

    private suspend fun savePvtResult(result: PvtResultEntity) {
        if (pendingPvtResult !== result) return
        try {
            repository.savePvtResult(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("WordPulse", "Vigilance test save failed: ${error.javaClass.simpleName}")
            if (pendingPvtResult === result) {
                mutablePvtTest.value = mutablePvtTest.value.copy(saveState = PvtSaveState.Failed)
            }
            return
        }
        if (pendingPvtResult === result) {
            pendingPvtResult = null
            mutablePvtTest.value = mutablePvtTest.value.copy(saveState = PvtSaveState.Idle)
            mutableEvents.tryEmit(WordPulseEvent("3-minute vigilance test saved"))
        }
    }

    private fun percentile(sorted: List<Long>, fraction: Double): Double? {
        if (sorted.isEmpty()) return null
        if (sorted.size == 1) return sorted.first().toDouble()
        val position = (sorted.lastIndex * fraction).coerceIn(0.0, sorted.lastIndex.toDouble())
        val lower = position.toInt()
        val upper = ceil(position).toInt().coerceAtMost(sorted.lastIndex)
        val weight = position - lower
        return sorted[lower] * (1.0 - weight) + sorted[upper] * weight
    }

    private companion object {
        const val PVT_DURATION_MS = 180_000L
        const val PVT_MIN_FOREPERIOD_MS = 2_000L
        const val PVT_MAX_FOREPERIOD_MS = 10_000L
        const val PVT_RESPONSE_TIMEOUT_MS = 2_000L
        const val PVT_LAPSE_THRESHOLD_MS = 500L
    }
}

class WordPulseViewModelFactory(
    private val repository: WordRepository,
    private val timeProvider: TimeProvider,
    private val sleepContextSource: SleepContextSource = NoSleepContextSource,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(WordPulseViewModel::class.java)) {
            return WordPulseViewModel(
                repository = repository,
                timeProvider = timeProvider,
                sleepContextSource = sleepContextSource,
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
