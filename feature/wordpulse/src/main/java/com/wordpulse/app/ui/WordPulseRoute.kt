package com.wordpulse.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun WordPulseRoute(viewModel: WordPulseViewModel, initialSessionId: String? = null, initialEdit: Boolean = false) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refreshSleepContext() }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val typingAlert by viewModel.typingAlertState.collectAsStateWithLifecycle()
    val failedSubmissions by viewModel.failedSubmissions.collectAsStateWithLifecycle()
    val correctionDrafts by viewModel.correctionDrafts.collectAsStateWithLifecycle()
    val latestPerformance by viewModel.latestPerformanceState.collectAsStateWithLifecycle()
    val sleepIntegration by viewModel.sleepIntegrationState.collectAsStateWithLifecycle()
    val pvtTest by viewModel.pvtTestState.collectAsStateWithLifecycle()
    val latestPvtSummary by viewModel.latestPvtSummary.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val editing = remember(initialSessionId, initialEdit) { androidx.compose.runtime.mutableStateOf(initialEdit && initialSessionId != null) }
    if (editing.value && initialSessionId != null) {
        WordSessionTimeEditor(initialSessionId, viewModel) { editing.value = false }
    }
    val healthPermissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { grantedPermissions -> viewModel.onHealthConnectPermissionsResult(grantedPermissions) }
    AlertnessOverlayHost(
        latestPerformance = latestPerformance,
        sleepIntegration = sleepIntegration,
        pvtTest = pvtTest,
        latestPvtSummary = latestPvtSummary,
        onRequestSleepPermission = {
            if (viewModel.healthConnectPermissions.isNotEmpty()) {
                healthPermissionLauncher.launch(viewModel.healthConnectPermissions)
            }
        },
        onRefreshSleep = viewModel::refreshSleepContext,
        onStartPvt = viewModel::startPvtTest,
        onPvtTap = viewModel::onPvtTap,
        onCancelPvt = viewModel::cancelPvtTest,
        onRetryPvtSave = viewModel::retryPvtSave,
    ) {
    WordPulseScreen(
        uiState = uiState,
        isCaptureFieldEmpty = viewModel.isCaptureFieldEmpty,
        bindCaptureField = viewModel::bindCaptureField,
        typingAlert = typingAlert,
        failedSubmissions = failedSubmissions,
        correctionDraft = correctionDrafts.firstOrNull(),
        events = viewModel.events,
        snackbarHostState = snackbarHostState,
        onCaptureValueChanged = viewModel::onCaptureValueChanged,
        onSubmitCurrent = viewModel::submitCurrent,
        onRetrySubmission = viewModel::retryFailedSubmission,
        onDiscardSubmission = viewModel::discardFailedSubmission,
        onResumeCorrection = viewModel::resumeCorrectionDraft,
        onDiscardCorrection = viewModel::discardCorrectionDraft,
        onTypingAlertAction = viewModel::onTypingAlertAction,
        onDismissTypingAlert = viewModel::dismissTypingAlert,
        onClearInput = viewModel::clearInput,
        onStartNewSession = viewModel::startNewSession,
        onDeleteAllData = viewModel::deleteAllData,
        onSearchChanged = viewModel::onSearchChanged,
        onSearchModeChanged = viewModel::onSearchModeChanged,
        onSearchSortChanged = viewModel::onSearchSortChanged,
        onSelectWord = viewModel::selectWord,
        onClearSelectedWord = viewModel::clearSelectedWord,
        initialSessionId = initialSessionId,
    )
    }
}
