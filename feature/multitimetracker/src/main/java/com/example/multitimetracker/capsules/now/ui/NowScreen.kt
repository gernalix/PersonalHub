// v479
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)
@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package com.example.multitimetracker.capsules.now.ui

import androidx.compose.runtime.mutableIntStateOf
import com.gernalix.personalhub.core.ui.HubFeedbackHost

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.IconButton
import androidx.compose.ui.platform.testTag
import androidx.compose.material.icons.filled.PlayArrow
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.multitimetracker.R
import com.example.multitimetracker.RandomTimerStore
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.example.multitimetracker.capsules.now.controller.NowCapsuleViewModel
import com.example.multitimetracker.capsules.now.controller.rankQuickStartTags
import com.example.multitimetracker.isTimedTag
import com.example.multitimetracker.model.HomeLoadState
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.perf.StartupPerfTrace
import com.example.multitimetracker.ui.components.AppTopBar
import com.example.multitimetracker.ui.components.ScreenHelpAction
import com.example.multitimetracker.ui.components.SessionEditDialog
import com.example.multitimetracker.ui.util.TagHierarchy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val NEW_SESSION_DRAFT_ID: Long = -1L

internal fun newSessionDraft(nowMs: Long): SessionUi =
    SessionUi(
        id = NEW_SESSION_DRAFT_ID,
        title = "",
        startMs = nowMs,
        endMs = null,
        tagIds = emptySet(),
        deletedAtMs = null
    )

internal fun updateNewSessionDraftTimes(draft: SessionUi, startMs: Long, endMs: Long?): SessionUi =
    draft.copy(startMs = startMs, endMs = endMs)

private val sessionEditorSaver = Saver<SessionUi?, android.os.Bundle>(
    save = { session ->
        session?.let {
            android.os.Bundle().apply {
                putLong("id", it.id)
                putString("title", it.title)
                putLong("start", it.startMs)
                it.endMs?.let { value -> putLong("end", value) }
                it.expectedEndMs?.let { value -> putLong("expectedEnd", value) }
                it.deletedAtMs?.let { value -> putLong("deleted", value) }
                putLongArray("tags", it.tagIds.toLongArray())
            }
        }
    },
    restore = { saved ->
        SessionUi(
            id = saved.getLong("id"),
            title = saved.getString("title").orEmpty(),
            startMs = saved.getLong("start"),
            endMs = if (saved.containsKey("end")) saved.getLong("end") else null,
            expectedEndMs = if (saved.containsKey("expectedEnd")) saved.getLong("expectedEnd") else null,
            tagIds = saved.getLongArray("tags")?.toSet().orEmpty(),
            deletedAtMs = if (saved.containsKey("deleted")) saved.getLong("deleted") else null,
        )
    },
)

internal fun shouldShowNowLoadingState(loadState: HomeLoadState): Boolean =
    loadState == HomeLoadState.Loading

internal fun shouldShowNowEmptyState(loadState: HomeLoadState, hasRunningRows: Boolean): Boolean =
    loadState == HomeLoadState.ReadyEmpty && !hasRunningRows

/**
 * NOW screen (session-only).
 *
 * Acceptance:
 * - Tap a running session -> STOP.
 * - Long-press -> Edit session.
 * - "Active tags" section always visible under sessions.
 * - Quick-start tags fill the body when idle and the lower half while sessions are running.
 */
@Composable
@Suppress("LongParameterList")
fun NowScreen(
    modifier: Modifier,
    capsule: NowCapsuleViewModel,
    onOpenTag: (Long) -> Unit,
    onOpenStatistics: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    showSeconds: Boolean,
    onShowSecondsChange: (Boolean) -> Unit,
    hideHoursIfZero: Boolean,
    onHideHoursIfZeroChange: (Boolean) -> Unit,
    keepScreenOn: Boolean,
    onKeepScreenOnChange: (Boolean) -> Unit,
) {
    val source = capsule.uiState.collectAsState()
    val state by remember(source) {
        derivedStateOf(structuralEqualityPolicy()) { source.value.copy(nowMs = 0L) }
    }
    // Only the duration rows observe the live clock. Gestures use the time of the tap.
    val clock = remember(source) { { source.value.nowMs } }
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var editingSession by rememberSaveable(stateSaver = sessionEditorSaver) { mutableStateOf<SessionUi?>(null) }
    var editingSessionIsNew by rememberSaveable { mutableStateOf(false) }
    var elapsedModeSessionIds by remember { mutableStateOf(setOf<Long>()) }
    var randomMaxMinutes by rememberSaveable { mutableStateOf("60") }
    var randomResultRevision by rememberSaveable { mutableIntStateOf(0) }
    // A notification can finish the same question while this screen is underneath.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { randomResultRevision += 1 }
    val randomDatabase = PersonalHubDatabase.get(context)

    fun openNewSessionDraft() {
        editingSession = newSessionDraft(System.currentTimeMillis())
        editingSessionIsNew = true
    }

    // v309 HOTFIX: defensive de-dup to avoid Compose LazyColumn key collisions.
    val visibleTags = remember(state.tags) {
        state.tags.filter { !it.isDeleted && !it.isArchived }.distinctBy { it.id }
    }
    val tagNameById = remember(visibleTags) { visibleTags.associate { it.id to it.name } }
    val runningRows = remember(state.runningSessions) {
        state.runningSessions
            .asSequence()
            .filter { it.endMs == null && it.deletedAtMs == null }
            .distinctBy { it.id }
            .toList()
    }
    val randomIdsRead by produceState<Pair<List<SessionUi>, Set<Long>>?>(null, randomDatabase, runningRows) {
        val ids = if (runningRows.any { it.expectedEndMs != null }) {
            withContext(Dispatchers.IO) {
                val saved = RandomTimerStore.randomSessionIds(context)
                runningRows.mapNotNullTo(mutableSetOf()) { it.id.takeIf(saved::contains) }
            }
        } else emptySet()
        value = runningRows to ids
    }
    val randomIdsReady = randomIdsRead?.first === runningRows
    val randomRunningSessionIds = randomIdsRead?.second.orEmpty()
    val regularRows = remember(runningRows, randomRunningSessionIds) {
        runningRows.filter { it.expectedEndMs == null && it.id !in randomRunningSessionIds }
    }
    val timedRows = remember(runningRows, randomIdsRead) {
        runningRows.filter { row ->
            row.expectedEndMs != null && row.id !in randomRunningSessionIds &&
                (randomIdsReady || randomIdsRead?.first?.any { it.id == row.id } == true)
        }
    }
    val chronology = state.chronologySessions
    val lastUsed = state.tagLastUsedMsByTagId
    val randomCompletedSession by produceState<SessionUi?>(
        null, randomDatabase, chronology, randomResultRevision,
    ) {
        value = withContext(Dispatchers.IO) { RandomTimerStore.resultToPrompt(context, chronology) }
    }
    val randomTimerStartEnabled = !state.isReadOnly &&
        (randomIdsReady || runningRows.none { it.expectedEndMs != null }) &&
        randomRunningSessionIds.isEmpty()
    val runningRowCount = regularRows.size + timedRows.size
    val rankedTagIds by produceState(
        emptyList<Long>(), visibleTags, chronology, lastUsed,
    ) {
        value = withContext(Dispatchers.Default) {
            rankQuickStartTags(visibleTags, chronology, lastUsed).map { it.id }
        }
    }
    val rankedQuickStartTags = remember(rankedTagIds, visibleTags) {
        val remaining = visibleTags.associateByTo(LinkedHashMap()) { it.id }
        rankedTagIds.mapNotNull(remaining::remove) + remaining.values
    }

    fun markRandomResultHandled(sessionId: Long) {
        RandomTimerStore.markAnswered(context, sessionId)
        randomResultRevision += 1
    }

    fun startQuickSession(tags: List<Tag>) {
        if (state.isReadOnly || tags.isEmpty()) return

        val selectedTagIds = tags.mapTo(linkedSetOf()) { it.id }
        val effectiveTagIds = TagHierarchy.closure(selectedTagIds, state.tagParentsByChild)
        val timedTagCount = visibleTags.count { it.id in effectiveTagIds && it.isTimedTag() }
        if (timedTagCount > 1) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    message = context.getString(R.string.timed_tag_single_per_session),
                    duration = SnackbarDuration.Short,
                )
            }
            return
        }

        // The shared owner feedback offers Undo only after its runtime receipts
        // prove the start reversible. Deleting the row is not an inverse of an alert.
        capsule.createNewSession(
            title = "",
            startMs = clock(),
            tagIds = effectiveTagIds,
        )
    }

    LaunchedEffect(state.homeLoadState, runningRowCount) {
        if (state.homeLoadState == HomeLoadState.Loading) return@LaunchedEffect
        withFrameNanos { }
        StartupPerfTrace.homeReady(
            state = state.homeLoadState.name,
            runningSessions = runningRowCount,
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppTopBar(
                title = stringResource(R.string.now),
                actions = {
                    IconButton(onClick = ::openNewSessionDraft, enabled = !state.isReadOnly,
                        modifier = Modifier.testTag("new-session-action")) {
                        Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.new_session))
                    }
                    ScreenHelpAction(
                        title = stringResource(R.string.now_intro_title),
                        body = stringResource(R.string.now_intro_body)
                    )
                }
            )
        },
        snackbarHost = { HubFeedbackHost(hostState = snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                if (state.homeLoadState == HomeLoadState.Loading || state.homeLoadState == HomeLoadState.Error) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 24.dp, bottom = 112.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        NowCapsuleUi.run {
                            render(
                                clock = clock,
                                regularRows = regularRows,
                                timedRows = timedRows,
                                tagNameById = tagNameById,
                                activeTags = emptyList(),
                                activeTagTotalsMsByTagId = state.activeTagTotalsMsByTagId,
                                runningMinStartByTagId = state.runningMinStartByTagId,
                                homeLoadState = state.homeLoadState,
                                showSeconds = showSeconds,
                                hideHoursIfZero = hideHoursIfZero,
                                showOnboardingIntro = false,
                                onOpenTag = onOpenTag,
                                onCreateSession = { openNewSessionDraft() },
                                onEditSession = {},
                                onStopSession = {},
                                onDeleteSession = {},
                                elapsedModeSessionIds = elapsedModeSessionIds,
                                onToggleTimedDisplayMode = {},
                            )
                        }
                        quickStartActions(
                            randomMaxMinutes = randomMaxMinutes,
                            onRandomMaxMinutesChange = { randomMaxMinutes = it },
                            randomTimerStartEnabled = randomTimerStartEnabled,
                            onNewSession = { openNewSessionDraft() },
                            onStartRandomTimer = {
                                capsule.createRandomTimer(
                                    maxMinutes = randomMaxMinutes.toIntOrNull() ?: 60,
                                    startMs = clock(),
                                )
                            },
                        )
                    }
                } else if (runningRowCount > 0) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(top = 12.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        NowCapsuleUi.run {
                            render(
                                clock = clock,
                                regularRows = regularRows,
                                timedRows = timedRows,
                                tagNameById = tagNameById,
                                activeTags = emptyList(),
                                activeTagTotalsMsByTagId = state.activeTagTotalsMsByTagId,
                                runningMinStartByTagId = state.runningMinStartByTagId,
                                homeLoadState = state.homeLoadState,
                                showSeconds = showSeconds,
                                hideHoursIfZero = hideHoursIfZero,
                                showOnboardingIntro = false,
                                onOpenTag = onOpenTag,
                                onCreateSession = { openNewSessionDraft() },
                                onEditSession = { sid ->
                                    if (state.isReadOnly) return@render
                                    val found = state.runningSessions.firstOrNull { it.id == sid }
                                        ?: state.chronologySessions.firstOrNull { it.id == sid }
                                    if (found != null) {
                                        editingSession = found
                                        editingSessionIsNew = false
                                    }
                                },
                                onStopSession = { sid ->
                                    if (state.isReadOnly) return@render
                                    val s = state.runningSessions.firstOrNull { it.id == sid }
                                    if (s != null) capsule.stopRunningSession(s, System.currentTimeMillis())
                                },
                                onDeleteSession = { sid ->
                                    if (!state.isReadOnly) {
                                        capsule.deleteSession(sid)
                                    }
                                },
                                elapsedModeSessionIds = elapsedModeSessionIds,
                                onToggleTimedDisplayMode = { sid ->
                                    elapsedModeSessionIds = if (sid in elapsedModeSessionIds) {
                                        elapsedModeSessionIds - sid
                                    } else {
                                        elapsedModeSessionIds + sid
                                    }
                                }
                            )
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(top = 4.dp),
                        contentPadding = PaddingValues(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item(key = "now_quick_start_running") {
                            QuickStartTagLauncher(
                                tags = rankedQuickStartTags,
                                enabled = !state.isReadOnly,
                                onStartSession = ::startQuickSession,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        quickStartActions(
                            randomMaxMinutes = randomMaxMinutes,
                            onRandomMaxMinutesChange = { randomMaxMinutes = it },
                            randomTimerStartEnabled = randomTimerStartEnabled,
                            onNewSession = { openNewSessionDraft() },
                            onStartRandomTimer = {
                                capsule.createRandomTimer(
                                    maxMinutes = randomMaxMinutes.toIntOrNull() ?: 60,
                                    startMs = clock(),
                                )
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item {
                            QuickStartTagLauncher(
                                tags = rankedQuickStartTags,
                                enabled = !state.isReadOnly,
                                onStartSession = ::startQuickSession,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        quickStartActions(
                            randomMaxMinutes = randomMaxMinutes,
                            onRandomMaxMinutesChange = { randomMaxMinutes = it },
                            randomTimerStartEnabled = randomTimerStartEnabled,
                            onNewSession = { openNewSessionDraft() },
                            onStartRandomTimer = {
                                capsule.createRandomTimer(
                                    maxMinutes = randomMaxMinutes.toIntOrNull() ?: 60,
                                    startMs = clock(),
                                )
                            },
                        )
                    }
                }
            }

            randomCompletedSession?.let { session ->
                RandomTimerResultDialog(
                    session = session,
                    onDismiss = {
                        RandomTimerStore.dismissResult(context, session)
                        randomResultRevision += 1
                    },
                    onSubmit = { markRandomResultHandled(session.id) },
                )
            }

            editingSession?.let { s ->
                SessionEditDialog(
                    session = s,
                    isNewSession = editingSessionIsNew,
                    onAddTag = capsule::addTag,
                    tags = visibleTags,
                    tagLastUsedMsByTagId = state.tagLastUsedMsByTagId,
                    tagParentsByChild = state.tagParentsByChild,
                    showSeconds = showSeconds,
                    referenceNowMs = remember(s.id) { System.currentTimeMillis() },
                    readOnly = state.isReadOnly,
                    onSaveMeta = { id, newTitle, newTagIds ->
                        if (!editingSessionIsNew) {
                            capsule.updateSession(id, newTitle, newTagIds)
                        }
                        editingSession = null
                    },
                    onCreateNewSession = { newTitle, startMs, newTagIds, onCreated ->
                        capsule.createNewSession(newTitle, startMs, newTagIds, onCreated)
                    },
                    onSaveTimes = { id, startMs, endMsOrNull ->
                        if (editingSessionIsNew) {
                            editingSession = updateNewSessionDraftTimes(editingSession ?: s, startMs, endMsOrNull)
                        } else {
                            capsule.updateSessionTimes(id, startMs, endMsOrNull)
                            editingSession = null
                        }
                    },
                    onDelete = { id ->
                        capsule.deleteSession(id)
                        editingSession = null
                    },
                    onDismiss = { editingSession = null }
                )
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.quickStartActions(
    randomMaxMinutes: String,
    onRandomMaxMinutesChange: (String) -> Unit,
    randomTimerStartEnabled: Boolean,
    onNewSession: () -> Unit,
    onStartRandomTimer: () -> Unit,
) {
    item(key = "now_new_session_action") {
        NewSessionButton(onClick = onNewSession)
    }
    item(key = "now_random_timer_card") {
        RandomTimerCard(
            maxMinutes = randomMaxMinutes,
            onMaxMinutesChange = { onRandomMaxMinutesChange(it.filter(Char::isDigit).take(4)) },
            enabled = randomTimerStartEnabled,
            onStart = onStartRandomTimer,
        )
    }
}

@Composable
private fun NewSessionButton(onClick: () -> Unit) {
    Button(onClick = onClick) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null)
        Text(
            text = stringResource(R.string.new_session),
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun RandomTimerCard(
    maxMinutes: String,
    onMaxMinutesChange: (String) -> Unit,
    enabled: Boolean,
    onStart: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = maxMinutes,
                onValueChange = onMaxMinutesChange,
                label = { Text(stringResource(R.string.random_timer_max_minutes)) },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            Button(
                enabled = enabled && (maxMinutes.toIntOrNull() ?: 0) > 0,
                onClick = onStart,
            ) {
                Text(stringResource(R.string.random_timer_start))
            }
        }
    }
}

@Composable
internal fun RandomTimerResultDialog(
    session: SessionUi,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
    focusMinutes: Boolean = false,
) {
    val context = LocalContext.current
    val minutes = remember(session.id) { FocusRequester() }
    var guess by rememberSaveable(session.id) { mutableStateOf("") }
    var submitted by rememberSaveable(session.id) { mutableStateOf(false) }
    val target = if (submitted) RandomTimerStore.targetMinutes(context, session.id) else null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val keyboard = LocalSoftwareKeyboardController.current
            Text(stringResource(R.string.random_timer_prompt_title), Modifier.clickable {
                minutes.requestFocus()
                keyboard?.show()
            })
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = guess,
                    onValueChange = { guess = it.filter(Char::isDigit).take(4) },
                    modifier = Modifier.focusRequester(minutes),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.random_timer_guess_minutes)) },
                    singleLine = true,
                )
                LaunchedEffect(session.id) {
                    if (focusMinutes && !submitted) minutes.requestFocus()
                }
                if (submitted && target != null) {
                    val guessed = guess.toIntOrNull() ?: 0
                    val ratio = if (target > 0) guessed.toDouble() / target.toDouble() else 0.0
                    Text(stringResource(R.string.random_timer_result, target, "%.2f".format(java.util.Locale.US, ratio)))
                }
            }
        },
        confirmButton = {
            Button(
                enabled = submitted || (guess.toIntOrNull() ?: 0) > 0,
                onClick = {
                    if (submitted) onSubmit() else submitted = true
                },
            ) {
                Text(stringResource(if (submitted) R.string.ok else R.string.salva))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.annulla)) } },
    )
}
