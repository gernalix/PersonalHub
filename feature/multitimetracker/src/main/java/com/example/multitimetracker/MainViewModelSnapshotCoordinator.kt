// v471
// v470
package com.example.multitimetracker

import android.content.Context
import android.util.Log
import android.widget.Toast
import com.example.multitimetracker.core.contracts.TaggedSessionRecord
import com.example.multitimetracker.core.contracts.ClosedSessionRecord
import com.example.multitimetracker.core.session.AutoConsistencyCore
import com.example.multitimetracker.core.session.SessionCore
import com.example.multitimetracker.export.buildSessionOnlyRuntimeTasks
import com.example.multitimetracker.capsules.chains.public.ChainsSnapshot
import com.example.multitimetracker.capsules.alerts.state.TimerAlertRestoreResult
import com.example.multitimetracker.capsules.quickevents.public.QuickEventsSnapshot
import com.example.multitimetracker.capsules.sessions.public.SessionsSnapshotReadModel
import com.example.multitimetracker.capsules.sessions.public.SessionsRuntimeState
import com.example.multitimetracker.capsules.tags.public.TagsSnapshotProjection
import com.example.multitimetracker.model.LifePeriod
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.Task
import com.example.multitimetracker.model.TimeEngine
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.model.UiState
import com.example.multitimetracker.model.HomeLoadState
import com.example.multitimetracker.model.homeLoadStateFor
import com.example.multitimetracker.perf.StartupPerfTrace
import com.example.multitimetracker.persistence.PersistentMutationTracker
import com.example.multitimetracker.persistence.PersistentSaveOrigin
import com.example.multitimetracker.persistence.PersistentSnapshotSaveGate
import com.example.multitimetracker.persistence.SnapshotSqlite
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.SnapshotWriteFence
import com.example.multitimetracker.persistence.SnapshotWriteVersion
import com.example.multitimetracker.persistence.StaleSnapshotWrite
import com.example.multitimetracker.persistence.TimerAlertTrash
import com.example.multitimetracker.persistence.DuplicateTimerAlertRestore
import com.example.multitimetracker.persistence.PersistentSnapshotLoadState
import com.example.multitimetracker.persistence.PersistentSaveResult
import com.example.multitimetracker.util.CapsuleWriteApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(CapsuleWriteApi::class)
internal class MainViewModelSnapshotCoordinator(
    private val currentAppVersionCodeLong: (Context) -> Long,
    private val autoConsistencyRevision: Long,
    private val viewModelScope: CoroutineScope,
    private val appContext: () -> Context?,
    private val readState: () -> UiState,
    private val updateState: ((UiState) -> UiState) -> Unit,
    private val sessionCore: (Context) -> SessionCore,
    private val importRuntimeSnapshot: (
        tasks: List<Task>,
        tags: List<Tag>,
        closedSessions: List<ClosedSessionRecord>,
        tagSessions: List<TaggedSessionRecord>,
        runtimeSnapshot: TimeEngine.RuntimeSnapshot,
    ) -> Unit,
    private val exportRuntimeSnapshot: () -> TimeEngine.RuntimeSnapshot,
    private val readLifePeriods: () -> List<LifePeriod>,
    private val replaceLifePeriods: (List<LifePeriod>) -> Unit,
    private val readTimeFenceRules: () -> List<TimeFenceRule>,
    private val replaceTimeFenceRules: (List<TimeFenceRule>) -> Unit,
    private val readQuickEvents: () -> QuickEventsSnapshot,
    private val replaceQuickEvents: (QuickEventsSnapshot) -> Unit,
    private val readChains: () -> ChainsSnapshot,
    private val replaceChains: (ChainsSnapshot) -> Unit,
    private val readSessionsRuntime: () -> SessionsRuntimeState,
    private val replaceSessionsRuntime: (SessionsRuntimeState) -> Unit,
    private val readTags: () -> List<Tag>,
    private val replaceTags: (List<Tag>) -> Unit,
    private val prepareSnapshotTags: (SnapshotStore.Snapshot) -> TagsSnapshotProjection,
    private val mergeSnapshotTags: (canonicalTags: List<Tag>, runtimeTags: List<Tag>) -> List<Tag>,
    private val selectCanonicalTags: (currentTags: List<Tag>, persistedCanonicalTags: List<Tag>) -> List<Tag>,
    private val selectTagsForAuthoritativeRead: (
        context: Context,
        currentTags: List<Tag>,
        persistedCanonicalTags: List<Tag>,
    ) -> List<Tag>,
    private val rememberRuntimeCanonicalTags: (List<Tag>) -> Unit,
    private val replaceRuntimeCanonicalTags: (List<Tag>) -> Unit,
    private val repairAutoDerivedSessionTitlesFromPersistedSnapshot: (Context, List<Tag>) -> Unit,
    private val repairPersistedTagNames: (Context, List<Tag>) -> Unit,
    private val withResolvedTagDefinitions: (SnapshotStore.Snapshot, List<Tag>) -> SnapshotStore.Snapshot,
    private val withResolvedTagSessionNames: (SnapshotStore.Snapshot) -> SnapshotStore.Snapshot,
    private val prepareSessionsSnapshotReadModel: (
        context: Context,
        snapshot: SnapshotStore.Snapshot,
        tags: List<Tag>,
    ) -> SessionsSnapshotReadModel,
    private val readAuthoritativeSessionsSnapshotReadModel: (
        context: Context,
        tags: List<Tag>,
        persistedSnapshotTags: List<Tag>,
    ) -> SessionsSnapshotReadModel?,
    private val resolveSessionsSnapshotReadModelTags: (
        readModel: SessionsSnapshotReadModel,
        tags: List<Tag>,
    ) -> SessionsSnapshotReadModel,
    private val bootstrapSessionsTablesIfEmpty: (
        context: Context,
        legacyTasks: List<Task>,
        tags: List<Tag>,
        legacyClosedSessionRecords: List<ClosedSessionRecord>,
        nowMs: Long,
        currentAppVersionCode: Long,
    ) -> Unit,
    private val readTagParentsByChild: () -> Map<Long, Set<Long>>,
    private val replaceTagParentsByChild: (Map<Long, Set<Long>>) -> Unit,
    private val reconcileRuntimeAlarms: (Context, List<TimeFenceRule>, List<SessionUi>, List<Tag>, Long) -> Unit,
    private val setPersistenceFailureReport: (String?) -> Unit,
    private val onSnapshotReloaded: (Context) -> Unit = {},
    private val onSessionSnapshotReloaded: (Context) -> Unit = {},
    private val showPersistenceFailureToast: (Context) -> Unit,
) {
    private val trackedTimedSessionAlarmIds = mutableSetOf<Long>()

    private fun reconcileTimeFenceAlarms(
        context: Context,
        rules: List<TimeFenceRule>,
        sessions: List<SessionUi>,
        tags: List<Tag>,
        nowMs: Long,
    ) {
        reconcileRuntimeAlarms(context, rules, sessions, tags, nowMs)
    }

    private data class PreparedSnapshotRuntimeState(
        val tags: List<Tag>,
        val sessions: SessionsSnapshotReadModel,
    )

    private data class AppliedSnapshotState(
        val tags: List<Tag>,
        val closedSessions: List<ClosedSessionRecord>,
        val snapshotTasks: List<Task>,
    )

    private enum class InstallAtMsPolicy {
        FROM_SNAPSHOT,
        KEEP_EARLIEST,
    }

    private var sessionsRefreshJob: Job? = null
    private var postLoadSyncJob: Job? = null
    private var autoBackupJob: Job? = null
    private var snapshotHistoryCompactionJob: Job? = null
    private val persistenceGate = PersistentSnapshotSaveGate()
    private var lastPersistedSnapshot: SnapshotStore.Snapshot? = null
    @Volatile private var lastLoadedSnapshotVersion: SnapshotWriteVersion? = null
    @Volatile private var sessionTransitionInProgress = false
    val loadStates get() = persistenceGate.loadStates

    fun isWriteReady(): Boolean =
        !sessionTransitionInProgress && persistenceGate.currentLoadState() == PersistentSnapshotLoadState.Ready && lastLoadedSnapshotVersion != null

    fun sessionWriteDatabase() = lastLoadedSnapshotVersion?.database
        ?.takeIf { sessionTransitionInProgress || isWriteReady() }

    suspend fun transitionSession(
        command: com.example.multitimetracker.persistence.SessionTransitionCommand,
        onCommitted: (com.example.multitimetracker.persistence.CommittedSessionTransition) -> Unit = {},
        deliver: (com.example.multitimetracker.capsules.alerts.public.PlannedTimeFenceEffect) -> Boolean,
    ): Boolean {
        val context = appContext() ?: return false
        // Reserve the UI version under the synchronous gate; never hold its thread
        // lock across a Room suspension or a switch to the Main dispatcher.
        val reservation = persistenceGate.execute(PersistentSaveOrigin.STATE_MUTATION) { _, _ ->
            val version = checkNotNull(lastLoadedSnapshotVersion)
            sessionTransitionInProgress = true
            persistenceGate.markLoading()
            version
        } as? com.example.multitimetracker.persistence.PersistentSaveResult.Saved ?: return false
        var committed = false
        var completed = false
        var noChange = false
        try {
            postLoadSyncJob?.cancelAndJoin()
            sessionsRefreshJob?.cancelAndJoin()
            val loaded = SnapshotStore.loadForUpdate(context)
            if (loaded.version != reservation.value) throw StaleSnapshotWrite()
            val transition = com.example.multitimetracker.persistence.SessionTransitions.commit(context, loaded, command)
                ?: run {
                    noChange = true
                    return false
                }
            committed = true
            onCommitted(transition)
            check(com.example.multitimetracker.persistence.SessionTransitionRuntime.complete(context, transition,
                reconcile = {
                    val loadedAfterCommit = SnapshotStore.loadForUpdate(context)
                    if (loadedAfterCommit.version != transition.version) throw StaleSnapshotWrite()
                    val snapshot = loadedAfterCommit.snapshot ?: throw StaleSnapshotWrite()
                    val prepared = prepareSnapshotRuntimeState(context, snapshot)
                    val running = prepared.sessions.runtimeState.runningSessions
                    withContext(Dispatchers.Main.immediate) {
                        if (com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context) !== transition.version.database)
                            throw StaleSnapshotWrite()
                        lastLoadedSnapshotVersion = loadedAfterCommit.version
                        applySnapshot(context, snapshot, InstallAtMsPolicy.KEEP_EARLIEST,
                            rememberPersisted = true, prepared = prepared, reconcileLegacyAlarms = false)
                        // Keep already accepted prompts while publishing the committed rows.
                        onSessionSnapshotReloaded(context)
                    }
                    val now = System.currentTimeMillis()
                    reconcileTimeFenceAlarms(context, snapshot.timeFenceRules, running, prepared.tags, now)
                    TimedSessionSupport.syncScheduledAlarms(context, running, prepared.tags,
                        trackedTimedSessionAlarmIds, now, affectedSessionIds = transition.affectedSessionIds)
                },
                deliver = { effect -> withContext(Dispatchers.Main.immediate) {
                    if (com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context) !== transition.version.database)
                        throw StaleSnapshotWrite()
                    deliver(effect)
                } },
                deliverNativeCompletion = { effect -> withContext(Dispatchers.Main.immediate) {
                    if (com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context) !== transition.version.database)
                        throw StaleSnapshotWrite()
                    TimedSessionSupport.showCompletionNotificationIfNeeded(
                        context, effect.session, effect.tags, transition.transactionId,
                    )
                } },
            ))
            completed = true
            return true
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            withContext(Dispatchers.Main.immediate) {
                val message = if (committed) R.string.session_transition_incomplete
                    else if (error is StaleSnapshotWrite) R.string.snapshot_write_changed
                    else R.string.session_transition_failed
                com.gernalix.personalhub.core.ui.HubFeedback.post(context.getString(message))
            }
            return false
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                sessionTransitionInProgress = false
                // Reload actual committed state even on cancellation. Runtime reconciliation
                // is idempotent; captured external effects are never replayed here.
                if (completed || noChange) {
                    persistenceGate.markReady()
                    if (completed) scheduleAutoBackup()
                    // Preserve the ordinary clock-driven expiry sweep. If a future
                    // deadline passes after the SQL edit, that is a later timer event,
                    // not a missing external effect of the completed metadata edit.
                    val now = System.currentTimeMillis()
                    if (readSessionsRuntime().runningSessions.any { (it.expectedEndMs ?: Long.MAX_VALUE) <= now + 50L }) {
                        scheduleSessionsRefresh(context, now)
                    }
                } else if (!isWriteReady()) runCatching {
                    // Preserve any prompt already accepted before a later effect failed.
                    // Reconcile actual alarms without replaying planned external effects.
                    reloadSnapshot(context, finishLoading = false)
                    check(persistenceGate.currentLoadState() != PersistentSnapshotLoadState.Failed)
                    TimedSessionSupport.syncScheduledAlarms(context, readSessionsRuntime().runningSessions,
                        readTags(), trackedTimedSessionAlarmIds, System.currentTimeMillis())
                    persistenceGate.markReady()
                    scheduleAutoBackup()
                }.onFailure {
                    persistenceGate.markFailed()
                    setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
                }
            }
        }
    }

    suspend fun changeChainDefinition(change: com.example.multitimetracker.capsules.chains.public.ChainDefinitionChange): Boolean {
        val context = appContext() ?: return false
        var attempted = false
        var committed = false
        var failure: Exception? = null
        try {
            persistenceGate.execute(PersistentSaveOrigin.STATE_MUTATION) { _, _ ->
                attempted = true
                // Prevent a queued background save from adopting the new revision while
                // its UI still contains the old association. Reload publishes readiness.
                persistenceGate.markLoading()
                val version = checkNotNull(lastLoadedSnapshotVersion)
                committed = com.example.multitimetracker.persistence.ChainDefinitionTransitions.change(context, version, change) != null
            }
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: Exception) { failure = error }
        if (attempted) withContext(Dispatchers.Main.immediate) {
            runCatching { reloadFromSnapshot(context) }.onFailure {
                persistenceGate.markFailed()
                setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
            }
            failure?.let { error ->
                val message = if (error is StaleSnapshotWrite && isWriteReady()) R.string.snapshot_write_changed
                    else R.string.chain_write_failed
                com.gernalix.personalhub.core.ui.HubFeedback.post(context.getString(message))
            }
        }
        return committed
    }

    suspend fun restoreTrashedTimerAlert(selection: TimeFenceRule): TimerAlertRestoreResult =
        changeTimerTrash(TimerAlertRestoreResult.FAILED) { context, version ->
            val rules = readTimeFenceRules()
            if (selection !in rules) return@changeTimerTrash TimerAlertRestoreResult.FAILED
            val committed = try {
                TimerAlertTrash.restore(context, version, selection, rules)
            } catch (_: DuplicateTimerAlertRestore) {
                return@changeTimerTrash TimerAlertRestoreResult.DUPLICATE
            } ?: return@changeTimerTrash TimerAlertRestoreResult.FAILED
            adoptTimerAlertWrite(committed.version) { current ->
                current.map { if (it.id == selection.id) committed.value else it }
            }
            TimerAlertRestoreResult.RESTORED
        }

    suspend fun purgeTrashedTimerAlerts(selection: List<TimeFenceRule>): Boolean =
        changeTimerTrash(false) { context, version ->
            if (!readTimeFenceRules().containsAll(selection)) return@changeTimerTrash false
            val committed = TimerAlertTrash.purge(context, version, selection) ?: return@changeTimerTrash false
            val removed = selection.mapTo(hashSetOf()) { it.id }
            adoptTimerAlertWrite(committed) { current -> current.filterNot { it.id in removed } }
            true
        }

    private fun adoptTimerAlertWrite(version: SnapshotWriteVersion, update: (List<TimeFenceRule>) -> List<TimeFenceRule>) {
        lastLoadedSnapshotVersion = version
        lastPersistedSnapshot = lastPersistedSnapshot?.let { previous ->
            previous.copy(timeFenceRules = update(previous.timeFenceRules))
        }
        replaceTimeFenceRules(update(readTimeFenceRules()))
    }

    private suspend fun <T> changeTimerTrash(failed: T, change: (Context, SnapshotWriteVersion) -> T): T =
        withContext(NonCancellable + Dispatchers.IO) {
            val context = appContext() ?: return@withContext failed
            try {
                val result = persistenceGate.execute(PersistentSaveOrigin.STATE_MUTATION) { _, _ ->
                    val version = checkNotNull(lastLoadedSnapshotVersion)
                    try {
                        change(context, version)
                    } catch (error: StaleSnapshotWrite) {
                        persistenceGate.markLoading()
                        throw error
                    }
                }
                (result as? PersistentSaveResult.Saved)?.value ?: failed
            } catch (_: StaleSnapshotWrite) {
                withContext(Dispatchers.Main.immediate) {
                    runCatching { reloadFromSnapshot(context) }.onFailure {
                        persistenceGate.markFailed()
                        setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
                    }
                }
                failed
            } catch (error: Exception) {
                Log.w("MTT_TIMER", "Failed to update the Timer alert trash", error)
                failed
            }
        }

    suspend fun stopChainRun(expected: com.example.multitimetracker.model.ActiveChainRun): Boolean {
        val context = appContext() ?: return false
        var attempted = false
        var committed = false
        var failure: Exception? = null
        try {
            persistenceGate.execute(PersistentSaveOrigin.STATE_MUTATION) { _, _ ->
                attempted = true
                // Prevent a queued background save from adopting the new revision while
                // its UI still contains the old association. Reload publishes readiness.
                persistenceGate.markLoading()
                val version = checkNotNull(lastLoadedSnapshotVersion)
                com.example.multitimetracker.persistence.ChainRunTransitions.stop(context, version, expected)
                committed = true
            }
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: Exception) { failure = error }
        if (attempted) withContext(Dispatchers.Main.immediate) {
            runCatching { reloadFromSnapshot(context) }.onFailure {
                persistenceGate.markFailed()
                setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
            }
            failure?.let { error ->
                val message = if (error is StaleSnapshotWrite && isWriteReady()) R.string.snapshot_write_changed
                    else R.string.chain_write_failed
                com.gernalix.personalhub.core.ui.HubFeedback.post(context.getString(message))
            }
        }
        return committed
    }

    fun markPersistenceLoading() {
        persistenceGate.markLoading()
    }

    fun markPersistenceReady() {
        if (!sessionTransitionInProgress) persistenceGate.markReady()
    }

    fun markPersistenceFailed() {
        persistenceGate.markFailed()
    }

    fun loadStartupHomeFromSessionTables(context: Context): Boolean {
        return runCatching {
            val runningSessions = StartupPerfTrace.section("startup_read_running_sessions") {
                sessionCore(context).readRunningSessions()
            }.filter { it.endMs == null && it.deletedAtMs == null }

            if (runningSessions.isNotEmpty()) {
                val activeCountByTagId = linkedMapOf<Long, Int>()
                val runningMinStartByTagId = linkedMapOf<Long, Long>()
                runningSessions.forEach { session ->
                    session.tagIds.forEach { tagId ->
                        activeCountByTagId[tagId] = (activeCountByTagId[tagId] ?: 0) + 1
                        val previous = runningMinStartByTagId[tagId]
                        if (previous == null || session.startMs < previous) {
                            runningMinStartByTagId[tagId] = session.startMs
                        }
                    }
                }
                val fastTags = buildStartupFastTags(
                    currentTags = readTags(),
                    activeCountByTagId = activeCountByTagId,
                    runningMinStartByTagId = runningMinStartByTagId,
                )
                val currentRuntime = readSessionsRuntime()

                updateState { current ->
                    current.copy(
                        nowMs = System.currentTimeMillis(),
                        homeLoadState = HomeLoadState.ReadyWithData,
                    )
                }
                replaceTags(fastTags)
                replaceSessionsRuntime(
                    currentRuntime.copy(
                        tasks = buildSessionOnlyRuntimeTasks(runningSessions),
                        chronologySessions = if (currentRuntime.chronologySessions.isEmpty()) {
                            runningSessions
                        } else {
                            currentRuntime.chronologySessions
                        },
                        runningSessions = runningSessions,
                        runningMinStartByTagId = runningMinStartByTagId,
                    )
                )
                StartupPerfTrace.mark(
                    "startup_home_fast_path_applied state=${HomeLoadState.ReadyWithData.name} " +
                        "running_sessions=${runningSessions.size}"
                )
                true
            } else if (!SnapshotSqlite.hasSnapshot(context)) {
                updateState { current ->
                    current.copy(
                        nowMs = System.currentTimeMillis(),
                        homeLoadState = HomeLoadState.ReadyEmpty,
                    )
                }
                replaceSessionsRuntime(readSessionsRuntime().copy(runningSessions = emptyList()))
                StartupPerfTrace.mark(
                    "startup_home_fast_path_applied state=${HomeLoadState.ReadyEmpty.name} running_sessions=0"
                )
                true
            } else {
                StartupPerfTrace.mark("startup_home_fast_path_pending_snapshot running_sessions=0")
                false
            }
        }.getOrElse { err ->
            StartupPerfTrace.mark("startup_home_fast_path_error=${err::class.java.simpleName}")
            false
        }
    }

    fun loadPersistedSnapshotIfAvailable(context: Context): Boolean {
        val loaded = SnapshotStore.loadForUpdate(context)
        lastLoadedSnapshotVersion = loaded.version
        val snap = loaded.snapshot ?: return false
        replaceRuntimeCanonicalTags(snap.tags)
        val applied = applySnapshot(
            context = context,
            snap = snap,
            installAtMsPolicy = InstallAtMsPolicy.FROM_SNAPSHOT,
            rememberPersisted = true,
        )
        persistenceGate.markReady()
        launchPostLoadSync(
            context = context,
            legacyTasks = applied.snapshotTasks,
            tags = applied.tags,
            legacyClosedSessionRecords = applied.closedSessions,
            runAutoConsistency = true,
        )
        scheduleAutoBackup()
        scheduleSnapshotHistoryCompaction(context)
        return true
    }

    private fun buildStartupFastTags(
        currentTags: List<Tag>,
        activeCountByTagId: Map<Long, Int>,
        runningMinStartByTagId: Map<Long, Long>,
    ): List<Tag> {
        if (activeCountByTagId.isEmpty() || currentTags.isEmpty()) return currentTags
        val byId = LinkedHashMap<Long, Tag>()
        currentTags.forEach { tag ->
            byId[tag.id] = tag.copy(
                activeChildrenCount = activeCountByTagId[tag.id] ?: tag.activeChildrenCount,
                lastStartedAtMs = runningMinStartByTagId[tag.id] ?: tag.lastStartedAtMs,
            )
        }
        return byId.values.toList()
    }

    fun reloadFromSnapshot(context: Context) = reloadSnapshot(context, finishLoading = !sessionTransitionInProgress)

    fun reloadAfterSessionTransitionUndo(context: Context) {
        // Session/chain/rule state changed together. Reload those projections without
        // clearing unrelated alert prompts through the general snapshot callbacks.
        runCatching {
            reloadSnapshot(context, finishLoading = false)
            check(persistenceGate.currentLoadState() != PersistentSnapshotLoadState.Failed)
            TimedSessionSupport.syncScheduledAlarms(context, readSessionsRuntime().runningSessions,
                readTags(), trackedTimedSessionAlarmIds, System.currentTimeMillis())
            onSessionSnapshotReloaded(context)
            if (!sessionTransitionInProgress) persistenceGate.markReady()
            scheduleAutoBackup()
        }.onFailure {
            persistenceGate.markFailed()
            setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
        }
    }

    private fun reloadSnapshot(context: Context, finishLoading: Boolean) {
        persistenceGate.markLoading()
        val loaded = SnapshotStore.loadForUpdate(context)
        lastLoadedSnapshotVersion = loaded.version
        val snap = loaded.snapshot ?: run {
            persistenceGate.markFailed()
            setPersistenceFailureReport(context.getString(R.string.persistence_failure_body))
            return
        }
        replaceRuntimeCanonicalTags(snap.tags)
        val applied = applySnapshot(
            context = context,
            snap = snap,
            installAtMsPolicy = InstallAtMsPolicy.KEEP_EARLIEST,
            rememberPersisted = true,
        )
        if (!finishLoading) return
        persistenceGate.markReady()
        launchPostLoadSync(
            context = context,
            legacyTasks = applied.snapshotTasks,
            tags = applied.tags,
            legacyClosedSessionRecords = applied.closedSessions,
            runAutoConsistency = false,
        )
        onSnapshotReloaded(context)
        scheduleAutoBackup()
        scheduleSnapshotHistoryCompaction(context)
    }

    fun persist(origin: PersistentSaveOrigin = PersistentSaveOrigin.STATE_MUTATION) {
        runCatching {
            persistOrThrow(showFailureUi = true, origin = origin)
        }
    }

    fun persistAsync(origin: PersistentSaveOrigin = PersistentSaveOrigin.STATE_MUTATION) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                persistCurrentSnapshotOrThrow(
                    showFailureUi = true,
                    allowDuringPendingRestart = false,
                    origin = origin,
                )
            }
        }
    }

    fun persistOrThrow(
        showFailureUi: Boolean,
        origin: PersistentSaveOrigin = PersistentSaveOrigin.STATE_MUTATION,
    ) {
        persistCurrentSnapshotOrThrow(
            showFailureUi = showFailureUi,
            allowDuringPendingRestart = false,
            origin = origin,
        )
    }

    private fun persistCurrentSnapshotOrThrow(
        showFailureUi: Boolean,
        allowDuringPendingRestart: Boolean,
        origin: PersistentSaveOrigin,
    ) {
        persistenceGate.execute(origin) { _, _ ->
            persistReadySnapshotOrThrow(
                showFailureUi = showFailureUi,
                allowDuringPendingRestart = allowDuringPendingRestart,
                notifySourceConflict = origin == PersistentSaveOrigin.STATE_MUTATION,
            )
        }
    }

    private fun persistReadySnapshotOrThrow(
        showFailureUi: Boolean,
        allowDuringPendingRestart: Boolean,
        notifySourceConflict: Boolean,
    ) {
        val ctx = appContext() ?: return
        try {
            val cur = readState()
            val runtime = exportRuntimeSnapshot()
            val persistedTags = SnapshotStore.load(ctx)?.tags.orEmpty()
            val snapshot = captureCurrentSnapshot(
                cur = cur,
                runtime = runtime,
                preferPersistedSnapshotDuringPendingRestart = !allowDuringPendingRestart,
            )
                .let { withResolvedTagDefinitions(it, persistedTags) }
                .let { withResolvedTagSessionNames(it) }

            val loadedVersion = checkNotNull(lastLoadedSnapshotVersion) { "Snapshot ownership must be loaded before saving" }
            val committed = SnapshotWriteFence.save(ctx, loadedVersion) {
                SnapshotStore.save(
                    context = ctx,
                    tasks = snapshot.tasks,
                    tags = snapshot.tags,
                    closedSessions = snapshot.closedSessions,
                    tagSessions = snapshot.tagSessions,
                    lifePeriods = snapshot.lifePeriods,
                    timeFenceRules = snapshot.timeFenceRules,
                    installAtMs = snapshot.installAtMs,
                    appUsageMs = snapshot.appUsageMs,
                    activeSessionStart = snapshot.activeSessionStart,
                    activeTagStart = snapshot.activeTagStart,
                    tagParents = snapshot.tagParents,
                    chains = snapshot.chains,
                    activeChainRun = snapshot.activeChainRun,
                    chronologySessions = snapshot.chronologySessions,
                    runningSessions = snapshot.runningSessions,
                    quickEventTemplates = snapshot.quickEventTemplates,
                    quickEventEntries = snapshot.quickEventEntries,
                    quickEventFieldDefinitions = snapshot.quickEventFieldDefinitions,
                    quickEventFieldValues = snapshot.quickEventFieldValues,
                    quickEventMacros = snapshot.quickEventMacros,
                    quickEventMacroActions = snapshot.quickEventMacroActions,
                    onTimeFenceRulesCommitted = { before, after ->
                        TimeFenceTimerScheduler.reconcileCommittedRandomAlerts(ctx, before, after)
                    },
                )
            }
            lastLoadedSnapshotVersion = committed.version
            lastPersistedSnapshot = snapshot
            setPersistenceFailureReport(null)
            scheduleSessionsRefresh(ctx, System.currentTimeMillis())
        } catch (t: Throwable) {
            if (t is StaleSnapshotWrite) {
                // An external owner committed newer state. Do not restore the old cached
                // snapshot or claim that this attempted edit was saved.
                persistenceGate.markLoading()
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    runCatching { reloadFromSnapshot(ctx) }.onSuccess {
                        if (notifySourceConflict && persistenceGate.currentLoadState() == PersistentSnapshotLoadState.Ready) {
                            com.gernalix.personalhub.core.ui.HubFeedback.post(ctx.getString(R.string.snapshot_write_changed))
                        }
                    }.onFailure {
                        persistenceGate.markFailed()
                        setPersistenceFailureReport(ctx.getString(R.string.persistence_failure_body))
                        if (showFailureUi) showPersistenceFailureToast(ctx)
                    }
                }
                throw t
            }
            restoreLastPersistedSnapshotInMemory()
            val failureDetail = buildString {
                append(t::class.java.simpleName.ifBlank { "Error" })
                val message = t.message?.takeIf { it.isNotBlank() }
                if (message != null) {
                    append(": ")
                    append(message)
                }
            }
            val failureReport = buildString {
                appendLine(ctx.getString(R.string.persistence_failure_body))
                appendLine()
                appendLine(failureDetail)
            }.trim()
            setPersistenceFailureReport(failureReport)
            if (showFailureUi) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    showPersistenceFailureToast(ctx)
                }
            }
            throw t
        }
    }

    fun rememberCurrentStateAsPersisted() {
        val loaded = appContext()?.let { SnapshotStore.loadForUpdate(it) }
        // This callback can acknowledge a fresh UI baseline, but cannot authorize a
        // previously loaded cache against a later, independently committed version.
        if (lastLoadedSnapshotVersion == null) lastLoadedSnapshotVersion = loaded?.version
        val persistedTags = loaded?.snapshot?.tags.orEmpty()
        lastPersistedSnapshot = captureCurrentSnapshot()
            .let { withResolvedTagDefinitions(it, persistedTags) }
            .let { withResolvedTagSessionNames(it) }
    }

    fun clearPersistenceFailureReport() {
        setPersistenceFailureReport(null)
    }


    fun scheduleAutoBackup() {
        val ctx = appContext() ?: return
        autoBackupJob?.cancel()
        autoBackupJob = viewModelScope.launch(Dispatchers.IO) {
            delay(1200)
            PersistentMutationTracker.requestExport(ctx)
        }
    }

    private fun scheduleSnapshotHistoryCompaction(context: Context) {
        snapshotHistoryCompactionJob?.cancel()
        val appCtx = context.applicationContext
        snapshotHistoryCompactionJob = viewModelScope.launch(Dispatchers.IO) {
            delay(5_000)
            var compactedInThisRun = false
            repeat(12) {
                val compacted = runCatching {
                    SnapshotSqlite.compactSnapshotHistoryStorage(appCtx)
                }.getOrDefault(false)
                if (!compacted) {
                    val retained = runCatching {
                        SnapshotSqlite.applyStorageRetention(appCtx)
                    }.getOrDefault(false)
                    if (compactedInThisRun || retained) {
                        runCatching { SnapshotSqlite.vacuumSnapshotHistoryIfCompacted(appCtx) }
                    }
                    return@launch
                }
                compactedInThisRun = true
                delay(750)
            }
        }
    }

    private fun applySnapshot(
        context: Context,
        snap: SnapshotStore.Snapshot,
        installAtMsPolicy: InstallAtMsPolicy,
        rememberPersisted: Boolean,
        prepared: PreparedSnapshotRuntimeState = prepareSnapshotRuntimeState(context, snap),
        reconcileLegacyAlarms: Boolean = true,
    ): AppliedSnapshotState {
        replaceRuntimeCanonicalTags(prepared.tags)
        val tagParentsByChild = buildTagParentsByChild(snap.tagParents)

        importRuntimeSnapshot(
            prepared.sessions.runtimeState.tasks,
            prepared.tags,
            prepared.sessions.runtimeState.closedSessions,
            prepared.sessions.runtimeState.tagSessions,
            prepared.sessions.runtimeSnapshot,
        )

        updateState { current ->
            current.copy(
                appUsageMs = snap.appUsageMs,
                appUsageRunningSinceMs = null,
                installAtMs = when (installAtMsPolicy) {
                    InstallAtMsPolicy.FROM_SNAPSHOT -> snap.installAtMs
                    InstallAtMsPolicy.KEEP_EARLIEST -> minOf(current.installAtMs, snap.installAtMs)
                },
                nowMs = System.currentTimeMillis(),
                homeLoadState = homeLoadStateFor(prepared.sessions.runtimeState.runningSessions),
            )
        }
        replaceTags(prepared.tags)
        replaceSessionsRuntime(prepared.sessions.runtimeState)
        replaceLifePeriods(snap.lifePeriods)
        replaceTimeFenceRules(snap.timeFenceRules)
        replaceQuickEvents(snap.toQuickEventsSnapshot())
        replaceChains(snap.toChainsSnapshot())
        replaceTagParentsByChild(tagParentsByChild)

        StartupPerfTrace.mark(
            "state_applied home_load_state=${homeLoadStateFor(prepared.sessions.runtimeState.runningSessions).name} " +
                "running_sessions=${prepared.sessions.runtimeState.runningSessions.count { it.endMs == null && it.deletedAtMs == null }}"
        )

        if (reconcileLegacyAlarms) {
            reconcileTimeFenceAlarms(
                context = context,
                rules = snap.timeFenceRules,
                sessions = prepared.sessions.runtimeState.runningSessions,
                tags = prepared.tags,
                nowMs = System.currentTimeMillis(),
            )
        }

        if (rememberPersisted) {
            // This is the snapshot just read from the authoritative DB. Re-capturing it here
            // repeats several DB reads and delays the first frame without strengthening rollback.
            lastPersistedSnapshot = snap
            clearPersistenceFailureReport()
        }

        return AppliedSnapshotState(
            tags = prepared.tags,
            closedSessions = prepared.sessions.runtimeState.closedSessions,
            snapshotTasks = snap.tasks,
        )
    }

    private fun launchPostLoadSync(
        context: Context,
        legacyTasks: List<Task>,
        tags: List<Tag>,
        legacyClosedSessionRecords: List<ClosedSessionRecord>,
        runAutoConsistency: Boolean,
    ) {
        postLoadSyncJob?.cancel()
        postLoadSyncJob = viewModelScope.launch(Dispatchers.IO) {
            bootstrapSessionsTablesIfEmpty(
                context,
                legacyTasks,
                tags,
                legacyClosedSessionRecords,
                System.currentTimeMillis(),
                currentAppVersionCodeLong(context),
            )
            scheduleSessionsRefresh(context, System.currentTimeMillis())

            if (!runAutoConsistency) return@launch

            val auto = AutoConsistencyCore.runIfNeeded(
                context = context,
                nowMs = System.currentTimeMillis(),
                currentPatch = autoConsistencyRevision,
            )
            if (auto.changed) {
                withContext(Dispatchers.Main) {
                    reloadFromSnapshot(context)
                }
            }
        }
    }

    fun scheduleSessionsRefresh(context: Context, nowMs: Long) {
        sessionsRefreshJob?.cancel()
        sessionsRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            delay(50)

            runCatching {
                val profile = com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context)
                val effectiveNowMs = System.currentTimeMillis().coerceAtLeast(nowMs)
                val currentTags = readTags()
                val previousRunningIds = readSessionsRuntime().runningSessions.mapTo(mutableSetOf()) { it.id }
                val persistedCanonicalTags = SnapshotStore.load(context)?.tags.orEmpty()
                val tagsForAuthoritativeRead = selectTagsForAuthoritativeRead(
                    context,
                    currentTags,
                    persistedCanonicalTags,
                )
                ensureActive()
                repairAutoDerivedSessionTitlesFromPersistedSnapshot(context, currentTags)
                TimedSessionSupport.reconcileExpiredSessions(
                    context = context,
                    tags = tagsForAuthoritativeRead,
                    nowMs = effectiveNowMs,
                    notify = true,
                    profileId = profile,
                )
                val authoritative = readAuthoritativeSessionsSnapshotReadModel(
                    context,
                    tagsForAuthoritativeRead,
                    persistedCanonicalTags,
                ) ?: return@runCatching
                val preferredCanonicalTags = selectCanonicalTags(
                    tagsForAuthoritativeRead,
                    persistedCanonicalTags,
                )
                val resolvedTags = mergeSnapshotTags(
                    if (preferredCanonicalTags.isNotEmpty()) preferredCanonicalTags else currentTags,
                    authoritative.tags,
                )
                val resolvedAuthoritative = resolveSessionsSnapshotReadModelTags(
                    authoritative,
                    resolvedTags,
                )
                ensureActive()
                rememberRuntimeCanonicalTags(resolvedTags)

                updateState {
                    requireSessionOnlyMode(true)
                    it.copy(
                        homeLoadState = homeLoadStateFor(resolvedAuthoritative.runtimeState.runningSessions),
                    )
                }
                replaceTags(resolvedTags)
                replaceSessionsRuntime(resolvedAuthoritative.runtimeState)

                TimedSessionSupport.syncScheduledAlarms(
                    context = context,
                    runningSessions = resolvedAuthoritative.runtimeState.runningSessions,
                    tags = resolvedTags,
                    trackedSessionIds = trackedTimedSessionAlarmIds,
                    nowMs = effectiveNowMs,
                    affectedSessionIds = previousRunningIds,
                )
                reconcileTimeFenceAlarms(
                    context = context,
                    rules = readTimeFenceRules(),
                    sessions = resolvedAuthoritative.runtimeState.runningSessions,
                    tags = resolvedTags,
                    nowMs = effectiveNowMs,
                )
            }
        }
    }

    private fun prepareSnapshotRuntimeState(
        context: Context,
        snap: SnapshotStore.Snapshot,
    ): PreparedSnapshotRuntimeState {
        val tagProjection = prepareSnapshotTags(snap)
        val sessions = prepareSessionsSnapshotReadModel(
            context,
            snap,
            tagProjection.tags,
        )
        val resolvedTags = mergeSnapshotTags(
            tagProjection.tags,
            sessions.tags,
        )
        val resolvedSessions = resolveSessionsSnapshotReadModelTags(
            sessions,
            resolvedTags,
        )
        return PreparedSnapshotRuntimeState(
            tags = resolvedTags,
            sessions = resolvedSessions,
        )
    }

    private fun captureCurrentSnapshot(
        cur: UiState = readState(),
        runtime: TimeEngine.RuntimeSnapshot = exportRuntimeSnapshot(),
        preferPersistedSnapshotDuringPendingRestart: Boolean = true,
    ): SnapshotStore.Snapshot {
        val context = appContext()
        val currentRuntime = readSessionsRuntime()
        val currentTags = readTags()
        val persistedCanonicalTags = context?.let { SnapshotStore.load(it)?.tags }.orEmpty()
        val preferredCanonicalTags = selectCanonicalTags(currentTags, persistedCanonicalTags)
        val cacheTags = if (preferredCanonicalTags.isNotEmpty()) preferredCanonicalTags else currentTags
        val authoritative = context?.let { resolvedContext ->
            readAuthoritativeSessionsSnapshotReadModel(
                resolvedContext,
                cacheTags,
                persistedCanonicalTags,
            )
        }
        val resolvedTags = mergeSnapshotTags(
            if (preferredCanonicalTags.isNotEmpty()) preferredCanonicalTags else currentTags,
            authoritative?.tags ?: currentTags,
        )
        val resolvedAuthoritative = authoritative?.let {
            resolveSessionsSnapshotReadModelTags(
                it,
                resolvedTags,
            )
        }
        val resolvedCurrentRuntime = resolveSessionsSnapshotReadModelTags(
            SessionsSnapshotReadModel(
                runtimeState = currentRuntime,
                runtimeSnapshot = runtime,
                activeTagStartByTagId = currentRuntime.runningMinStartByTagId,
                tags = currentTags,
            ),
            resolvedTags,
        )
        rememberRuntimeCanonicalTags(resolvedTags)
        val authoritativeHasChronology =
            resolvedAuthoritative?.runtimeState?.let {
                it.closedSessions.isNotEmpty() ||
                    it.tagSessions.isNotEmpty() ||
                    it.chronologySessions.isNotEmpty() ||
                    it.runningSessions.isNotEmpty()
            } == true
        val shouldUseAuthoritativeChronology =
            authoritativeHasChronology ||
                (currentRuntime.closedSessions.isEmpty() &&
                    currentRuntime.tagSessions.isEmpty() &&
                    currentRuntime.chronologySessions.isEmpty() &&
                currentRuntime.runningSessions.isEmpty())
        val selectedRuntime = if (shouldUseAuthoritativeChronology) {
            resolvedAuthoritative?.runtimeState ?: resolvedCurrentRuntime.runtimeState
        } else {
            resolvedCurrentRuntime.runtimeState
        }

        return SnapshotStore.Snapshot(
            tasks = selectedRuntime.tasks,
            tags = resolvedTags,
            closedSessions = selectedRuntime.closedSessions,
            tagSessions = selectedRuntime.tagSessions,
            lifePeriods = readLifePeriods(),
            timeFenceRules = readTimeFenceRules(),
            installAtMs = cur.installAtMs,
            appUsageMs = cur.appUsageMs,
            activeSessionStart = runtime.activeSessionStart,
            activeTagStart = runtime.activeTagStart.map { (sessionId, tagId, startTs) ->
                SnapshotStore.ActiveTag(sessionId = sessionId, tagId = tagId, startTs = startTs)
            },
            tagParents = flattenTagParents(readTagParentsByChild()),
            chains = readChains().chains,
            activeChainRun = readChains().activeChainRun,
            quickEventTemplates = readQuickEvents().templates,
            quickEventEntries = readQuickEvents().entries,
            quickEventFieldDefinitions = readQuickEvents().fieldDefinitions,
            quickEventFieldValues = readQuickEvents().fieldValues,
            quickEventMacros = readQuickEvents().macros,
            quickEventMacroActions = readQuickEvents().macroActions,
            chronologySessions = selectedRuntime.chronologySessions,
            runningSessions = selectedRuntime.runningSessions,
        )
    }

    private fun verifyRuntimeStateMatchesPrepared(
        expected: SnapshotStore.Snapshot,
        prepared: PreparedSnapshotRuntimeState,
    ): List<String> {
        val actual = readState()
        val actualRuntime = readSessionsRuntime()
        val actualTags = readTags()
        val mismatches = mutableListOf<String>()

        fun <T> diff(name: String, exp: T, act: T) {
            if (exp != act) mismatches += name
        }

        diff("tasks", prepared.sessions.runtimeState.tasks, actualRuntime.tasks)
        diff("tags", prepared.tags, actualTags)
        diff("closedSessions", prepared.sessions.runtimeState.closedSessions, actualRuntime.closedSessions)
        diff("tagSessions", prepared.sessions.runtimeState.tagSessions, actualRuntime.tagSessions)
        diff("chronologySessions", prepared.sessions.runtimeState.chronologySessions, actualRuntime.chronologySessions)
        diff("runningSessions", prepared.sessions.runtimeState.runningSessions, actualRuntime.runningSessions)
        diff("activeTagTotalsMsByTagId", prepared.sessions.runtimeState.activeTagTotalsMsByTagId, actualRuntime.activeTagTotalsMsByTagId)
        diff("runningMinStartByTagId", prepared.sessions.runtimeState.runningMinStartByTagId, actualRuntime.runningMinStartByTagId)
        diff("tagTotalsMsByTagId", prepared.sessions.runtimeState.tagTotalsMsByTagId, actualRuntime.tagTotalsMsByTagId)
        diff("tagLastUsedMsByTagId", prepared.sessions.runtimeState.tagLastUsedMsByTagId, actualRuntime.tagLastUsedMsByTagId)
        diff("activeTagStart", prepared.sessions.activeTagStartByTagId, actualRuntime.runningMinStartByTagId)
        diff("lifePeriods", expected.lifePeriods, readLifePeriods())
        diff("timeFenceRules", expected.timeFenceRules, readTimeFenceRules())
        diff("tagParentsByChild", buildTagParentsByChild(expected.tagParents), readTagParentsByChild())
        diff("chains", expected.chains, readChains().chains)
        diff("activeChainRun", expected.activeChainRun, readChains().activeChainRun)
        diff("appUsageMs", expected.appUsageMs, actual.appUsageMs)

        val actualEngineRuntime = exportRuntimeSnapshot()
        diff("runtime.activeSessionStart", prepared.sessions.runtimeSnapshot.activeSessionStart, actualEngineRuntime.activeSessionStart)
        diff(
            "runtime.activeTagStart",
            prepared.sessions.runtimeSnapshot.activeTagStart.sortedRuntimeActiveTags(),
            actualEngineRuntime.activeTagStart.sortedRuntimeActiveTags(),
        )

        return mismatches
    }

    private fun Sequence<Triple<Long, Long, Long>>.sortedRuntimeActiveTags(): List<Triple<Long, Long, Long>> {
        return sortedWith(compareBy({ it.first }, { it.second }, { it.third })).toList()
    }

    private fun List<Triple<Long, Long, Long>>.sortedRuntimeActiveTags(): List<Triple<Long, Long, Long>> {
        return sortedWith(compareBy({ it.first }, { it.second }, { it.third }))
    }

    private fun List<SnapshotStore.ActiveTag>.sortedByActiveTag(): List<SnapshotStore.ActiveTag> {
        return sortedWith(compareBy({ it.sessionId }, { it.tagId }, { it.startTs }))
    }

    private fun SnapshotStore.Snapshot.toChainsSnapshot(): ChainsSnapshot {
        return ChainsSnapshot(
            chains = chains,
            activeChainRun = activeChainRun,
        )
    }

    private fun SnapshotStore.Snapshot.toQuickEventsSnapshot(): QuickEventsSnapshot {
        return QuickEventsSnapshot(
            templates = quickEventTemplates,
            entries = quickEventEntries,
            fieldDefinitions = quickEventFieldDefinitions,
            fieldValues = quickEventFieldValues,
            macros = quickEventMacros,
            macroActions = quickEventMacroActions,
        )
    }

    private fun restoreLastPersistedSnapshotInMemory() {
        val snap = lastPersistedSnapshot ?: return
        val context = appContext() ?: return
        applySnapshot(
            context = context,
            snap = snap,
            installAtMsPolicy = InstallAtMsPolicy.FROM_SNAPSHOT,
            rememberPersisted = false,
        )
        scheduleSessionsRefresh(context, System.currentTimeMillis())
    }

    private fun buildTagParentsByChild(edges: List<SnapshotStore.TagParentEdge>): Map<Long, Set<Long>> {
        if (edges.isEmpty()) return emptyMap()
        return edges
            .asSequence()
            .filter { it.childId > 0L && it.parentId > 0L && it.childId != it.parentId }
            .groupBy { it.childId }
            .mapValues { (_, value) -> value.map { it.parentId }.toSet() }
    }

    private fun flattenTagParents(map: Map<Long, Set<Long>>): List<SnapshotStore.TagParentEdge> {
        if (map.isEmpty()) return emptyList()
        val out = ArrayList<SnapshotStore.TagParentEdge>()
        map.forEach { (child, parents) ->
            parents.forEach { parent ->
                if (child > 0L && parent > 0L && child != parent) {
                    out.add(SnapshotStore.TagParentEdge(childId = child, parentId = parent))
                }
            }
        }
        return out
    }
}
