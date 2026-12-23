package com.example.multitimetracker.capsules.sessions.controller

import android.content.Context
import android.util.Log
import com.example.multitimetracker.R
import com.example.multitimetracker.RandomTimerStore
import com.example.multitimetracker.SingleSubmitGuard
import com.example.multitimetracker.canonicalizeTaggedSessionRecords
import com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent
import com.example.multitimetracker.capsules.sessions.public.SessionOwnerPublicApi
import com.example.multitimetracker.capsules.sessions.public.SessionsSnapshotReadModel
import com.example.multitimetracker.capsules.sessions.public.SessionsRuntimePublicApi
import com.example.multitimetracker.capsules.sessions.public.SessionsRuntimeState
import com.example.multitimetracker.capsules.system.SessionOwnerCapsuleAccess
import com.example.multitimetracker.model.SessionUi
import com.example.multitimetracker.model.Tag
import com.example.multitimetracker.model.Task
import com.example.multitimetracker.model.TimeEngine
import com.example.multitimetracker.model.TimeFenceTrigger
import com.example.multitimetracker.export.buildSessionOnlyRuntimeTasks
import com.example.multitimetracker.core.session.SessionMirrorCore
import com.example.multitimetracker.newSessionSubmitKey
import com.example.multitimetracker.persistence.AuthoritativeSessionCache
import com.example.multitimetracker.persistence.AuthoritativeSessionCacheBuilder
import com.example.multitimetracker.persistence.SnapshotStore
import com.example.multitimetracker.persistence.UiPrefsStore
import com.example.multitimetracker.requireNoLegacyRuntimeBootstrap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class SessionOwnerCapsuleViewModel(
    private val access: SessionOwnerCapsuleAccess
) : SessionOwnerPublicApi, SessionsRuntimePublicApi {
    private val newSessionSubmitGuard = SingleSubmitGuard()
    private val liveRuntimeState = MutableStateFlow(SessionsRuntimeState())
    override val runtimeState: StateFlow<SessionsRuntimeState> = liveRuntimeState

    override fun runtimeStateValue(): SessionsRuntimeState = runtimeState.value

    override fun replaceRuntimeState(state: SessionsRuntimeState) {
        liveRuntimeState.value = state
    }

    override fun updateRuntimeState(transform: (SessionsRuntimeState) -> SessionsRuntimeState) {
        liveRuntimeState.update(transform)
    }

    override fun prepareSnapshotReadModel(
        context: Context,
        snapshot: SnapshotStore.Snapshot,
        tags: List<Tag>,
    ): SessionsSnapshotReadModel {
        val authoritative = ensureAuthoritativeSessionCache(
            context = context,
            snapshot = snapshot,
            tags = tags,
        )
        return authoritative.toSnapshotReadModel(tags = authoritative.tags)
    }

    override fun readAuthoritativeSnapshotReadModel(
        context: Context,
        tags: List<Tag>,
        persistedSnapshotTags: List<Tag>,
    ): SessionsSnapshotReadModel? {
        val authoritative = buildAuthoritativeSessionCache(
            context = context,
            tags = tags,
            persistedSnapshotTags = persistedSnapshotTags,
        ) ?: return null
        return authoritative.toSnapshotReadModel(tags = authoritative.tags)
    }

    override fun resolveSnapshotReadModelTags(
        readModel: SessionsSnapshotReadModel,
        tags: List<Tag>,
    ): SessionsSnapshotReadModel {
        val sessionTitlesById = (readModel.runtimeState.chronologySessions + readModel.runtimeState.runningSessions)
            .distinctBy { it.id }
            .associate { it.id to it.title }
        return readModel.copy(
            tags = tags,
            runtimeState = readModel.runtimeState.copy(
                tagSessions = canonicalizeTaggedSessionRecords(
                    tagSessions = readModel.runtimeState.tagSessions,
                    tags = tags,
                    sessionTitlesById = sessionTitlesById,
                ),
            ),
        )
    }

    override fun buildRuntimeSnapshotFromRunningSessions(
        runningSessions: List<SessionUi>,
    ): TimeEngine.RuntimeSnapshot {
        val activeSessionStart = runningSessions
            .filter { it.deletedAtMs == null && it.endMs == null }
            .associate { session -> session.id to session.startMs }
        val activeTagStart = runningSessions
            .asSequence()
            .filter { it.deletedAtMs == null && it.endMs == null }
            .flatMap { session ->
                session.tagIds.asSequence().map { tagId ->
                    Triple(session.id, tagId, session.startMs)
                }
            }
            .sortedRuntimeActiveTags()
        return TimeEngine.RuntimeSnapshot(
            activeSessionStart = activeSessionStart,
            activeTagStart = activeTagStart,
        )
    }

    override fun bootstrapTablesIfEmpty(
        context: Context,
        legacyTasks: List<Task>,
        tags: List<Tag>,
        legacyClosedSessionRecords: List<com.example.multitimetracker.core.contracts.ClosedSessionRecord>,
        nowMs: Long,
        currentAppVersionCode: Long,
    ) {
        try {
            val session = access.sessionCore(context)
            val alreadyDone = UiPrefsStore.getSessionsBootstrapDone(context)
            if (alreadyDone) return

            val lastLogged = UiPrefsStore.getLastLoggedAppVersionCode(context)
            UiPrefsStore.ensureFirstInstalledAppVersionCode(context, currentAppVersionCode)
            val actualFirstInstallTime = UiPrefsStore.currentFirstInstallTimeMs(context)
            val storedFirstInstallTime = UiPrefsStore.getStoredFirstInstallTimeMs(context)
            if (storedFirstInstallTime == null) {
                UiPrefsStore.setStoredFirstInstallTimeMs(context, actualFirstInstallTime)
            }
            val installTimeMismatch =
                (storedFirstInstallTime != null) && (storedFirstInstallTime != actualFirstInstallTime)
            if (installTimeMismatch) {
                UiPrefsStore.setSessionsBootstrapDone(context, true)
                UiPrefsStore.setStoredFirstInstallTimeMs(context, actualFirstInstallTime)
                return
            }
            val firstInstalled = UiPrefsStore.getFirstInstalledAppVersionCode(context)
            val isFreshInstall = (lastLogged == null) && (firstInstalled == currentAppVersionCode)
            if (isFreshInstall) {
                UiPrefsStore.setSessionsBootstrapDone(context, true)
                return
            }

            if (session.readAllSessions().isNotEmpty()) {
                UiPrefsStore.setSessionsBootstrapDone(context, true)
                return
            }

            val hasLegacySnapshotData =
                legacyTasks.isNotEmpty() || tags.isNotEmpty() || legacyClosedSessionRecords.isNotEmpty()
            if (hasLegacySnapshotData) {
                SessionMirrorCore.mirrorFromLegacySnapshot(
                    context = context,
                    tasks = legacyTasks,
                    tags = tags,
                    closedSessions = legacyClosedSessionRecords,
                    nowMs = nowMs,
                )
            }

            UiPrefsStore.setSessionsBootstrapDone(context, true)
        } catch (_: Throwable) {
            // Best-effort only.
        }
    }

    fun toggleSession(sessionId: Long) {
        if (access.blockWriteIfNeeded()) return
        val ctx = access.appContextOrNull() ?: return
        val now = System.currentTimeMillis()

        access.requireSessionOnlyMode()
        val session = access.sessionCore(ctx)
        val running = runtimeStateValue().runningSessions.firstOrNull { it.id == sessionId }

        if (running != null && running.endMs == null) {
            access.launchIo("stop sessionId=$sessionId") {
                access.stopSessionAtomically(sessionId, now)
            }
            return
        }

        val base = runtimeStateValue().chronologySessions.firstOrNull { it.id == sessionId }
            ?: session.readSessionById(sessionId = sessionId)
            ?: return
        access.launchIo("start existing sessionId=$sessionId") {
            access.startSessionAtomically(base.title, now, base.tagIds)
        }
    }

    fun addSession(title: String, tagIds: Set<Long>) {
        if (access.blockWriteIfNeeded()) return
        access.requireSessionOnlyMode()
        if (access.appContextOrNull() == null) return
        val now = System.currentTimeMillis()
        access.launchIo("start new session") {
            access.startSessionAtomically(title, now, tagIds)
        }
    }

    fun updateSession(sessionId: Long, newTitle: String, newTagIds: Set<Long>) {
        updateChronologySession(sessionId, newTitle, newTagIds)
    }

    fun updateSessionTags(sessionId: Long, newTagIds: Set<Long>) {
        val currentRuntime = runtimeStateValue()
        val curName = currentRuntime.chronologySessions.firstOrNull { it.id == sessionId }?.title
            ?: currentRuntime.runningSessions.firstOrNull { it.id == sessionId }?.title
            ?: ""
        updateSession(sessionId = sessionId, newTitle = curName, newTagIds = newTagIds)
    }

    fun deleteSession(sessionId: Long) {
        deleteChronologySession(sessionId)
    }

    override fun createRunningSession(
        title: String,
        startMs: Long,
        tagIds: Set<Long>,
        onCreated: (SessionUi) -> Unit
    ) {
        if (access.blockWriteIfNeeded()) return
        val ctx = access.appContextOrNull() ?: return
        val cleanTitle = title.trim()
        val cleanTagIds = tagIds.filter { it > 0L }.toSet()
        if (!newSessionSubmitGuard.tryAccept(newSessionSubmitKey(cleanTitle, startMs, cleanTagIds))) return
        access.launchIo("create running session") {
            val created = access.startSessionAtomically(cleanTitle, startMs, cleanTagIds,
                emitStart = cleanTitle.isNotBlank() || cleanTagIds.isNotEmpty()) ?: return@launchIo
            withContext(Dispatchers.Main.immediate) { access.onCreatedOnMain(created, onCreated) }
        }
    }

    override fun createRandomTimerSession(
        startMs: Long,
        targetMinutes: Int,
        onCreated: (SessionUi) -> Unit,
    ) {
        if (access.blockWriteIfNeeded()) return
        if (access.appContextOrNull() == null) return
        access.launchIo("create random timer") {
            val created = access.startRandomSessionAtomically(startMs, targetMinutes.coerceAtLeast(1)) ?: return@launchIo
            withContext(Dispatchers.Main.immediate) { access.onCreatedOnMain(created, onCreated) }
        }
    }

    override fun updateChronologySession(sessionId: Long, title: String, tagIds: Set<Long>) {
        if (access.blockWriteIfNeeded()) return
        val ctx = access.appContextOrNull() ?: return
        access.launchIo("update chronology sessionId=$sessionId") {
            runCatching {
                val session = access.sessionCore(ctx)
                val before = session.readSessionById(sessionId)
                if (before != null && before.endMs == null) {
                    access.editRunningSessionAtomically(sessionId, title, tagIds, System.currentTimeMillis())
                    return@launchIo
                }
                session.updateSessionMeta(sessionId, title, tagIds, userEdit = true)
                if (session.readSessionById(sessionId) == before) return@runCatching

                access.logUserEvent(
                    action = "SESSION_EDIT_META",
                    entityType = "SESSION",
                    entityId = sessionId,
                    summary = ctx.getString(R.string.audit_session_meta_updated, title.trim().ifBlank { sessionId.toString() }),
                    payload = JSONObject()
                        .put("sessionId", sessionId)
                        .put("title", title)
                        .put("tagIds", JSONArray(tagIds.toList().sorted())),
                    undoable = true
                )

            }.onFailure { err ->
                Log.e("SessionOwnerCapsule", "updateChronologySession failed (sessionId=$sessionId)", err)
                withContext(Dispatchers.Main) {
                    access.showSessionWriteFailed(ctx)
                }
            }
            access.scheduleSessionsRefresh(ctx, System.currentTimeMillis())
        }
    }

    override fun stopRunningSession(sessionId: Long, endMs: Long) {
        if (access.blockWriteIfNeeded() || access.appContextOrNull() == null) return
        access.launchIo("stop running sessionId=$sessionId") {
            access.stopSessionAtomically(sessionId, endMs)
        }
    }

    override fun updateChronologySessionTimes(sessionId: Long, startMs: Long, endMs: Long?) {
        if (access.blockWriteIfNeeded()) return
        val ctx = access.appContextOrNull() ?: return
        access.launchIo("update chronology times sessionId=$sessionId") {
            runCatching {
                val session = access.sessionCore(ctx)
                val before = session.readSessionById(sessionId)

                if (before != null && before.endMs == null && endMs != null) {
                    access.stopSessionAtomically(sessionId, endMs)
                    return@launchIo
                } else {
                    session.updateSessionTimes(sessionId, startMs, endMs, userEdit = true)
                    if (session.readSessionById(sessionId) == before) return@runCatching
                }
                if (before != null && !(before.endMs == null && endMs != null)) {
                    access.logUserEvent(
                        action = "SESSION_EDIT_TIME",
                        entityType = "SESSION",
                        entityId = sessionId,
                        summary = ctx.getString(R.string.audit_session_time_updated, before.title.ifBlank { sessionId.toString() }),
                        payload = JSONObject()
                            .put("sessionId", sessionId)
                            .put("beforeStartMs", before.startMs)
                            .put("beforeEndMs", before.endMs)
                            .put("afterStartMs", startMs)
                            .put("afterEndMs", endMs),
                        undoable = true
                    )
                }
            }.onFailure { err ->
                Log.e("SessionOwnerCapsule", "updateChronologySessionTimes failed (sessionId=$sessionId)", err)
                withContext(Dispatchers.Main) {
                    access.showSessionWriteFailed(ctx)
                }
            }
            access.scheduleSessionsRefresh(ctx, System.currentTimeMillis())
        }
    }

    override fun deleteChronologySession(sessionId: Long) {
        if (access.blockWriteIfNeeded()) return
        val ctx = access.appContextOrNull() ?: return
        access.launchIo("delete chronology sessionId=$sessionId") {
            runCatching {
                val session = access.sessionCore(ctx)
                val s = session.readSessionById(sessionId)
                if (s != null && s.endMs == null) {
                    access.deleteRunningSessionAtomically(sessionId, System.currentTimeMillis())
                    return@launchIo
                }
                session.softDeleteSession(sessionId, userEdit = true)

                if (s != null) {
                    access.logUserEvent(
                        action = "SESSION_DELETE",
                        entityType = "SESSION",
                        entityId = sessionId,
                        summary = ctx.getString(R.string.audit_session_deleted, s.title.ifBlank { sessionId.toString() }),
                        payload = JSONObject().put("sessionId", sessionId),
                        undoable = true
                    )
                }
            }.onFailure { err ->
                Log.e("SessionOwnerCapsule", "deleteChronologySession failed (sessionId=$sessionId)", err)
                withContext(Dispatchers.Main) {
                    access.showSessionDeleteFailed(ctx)
                }
            }
            access.scheduleSessionsRefresh(ctx, System.currentTimeMillis())
        }
    }

    suspend fun stopSessionWithPolicies(ctx: Context, sessionId: Long, endMs: Long) {
        val session = access.sessionCore(ctx)
        val before = session.readSessionById(sessionId) ?: return
        if (before.endMs != null) return

        val ignoreEnabled = UiPrefsStore.getIgnoreShortSessions(ctx)
        val thresholdSecs = UiPrefsStore.getIgnoreShortSessionsThresholdSecs(ctx)
        val durMs = (endMs - before.startMs).coerceAtLeast(0L)
        val isShort = ignoreEnabled && thresholdSecs > 0 && durMs < (thresholdSecs.toLong() * 1000L)

        if (isShort) {
            session.softDeleteSession(sessionId)
            access.logSystemEvent(
                action = "SESSION_IGNORED_SHORT",
                entityType = "SESSION",
                entityId = sessionId,
                summary = ctx.getString(R.string.audit_session_ignored_short),
                payload = JSONObject()
                    .put("sessionId", sessionId)
                    .put("durationMs", durMs)
                    .put("thresholdSecs", thresholdSecs)
            )
        } else {
            session.updateSessionTimes(sessionId = sessionId, startMs = before.startMs, endMs = endMs)

            val displayTitle = before.title.ifBlank { deriveSessionNameFromTags(before.tagIds, access.tags()) }
            access.logSystemEvent(
                action = "ALERT_EVENT_EMITTED",
                entityType = "SESSION",
                entityId = sessionId,
                summary = "TimeFence event emitted",
                payload = JSONObject()
                    .put("trigger", TimeFenceTrigger.ON_STOP.name)
                    .put("sessionId", sessionId)
                    .put("title", displayTitle)
                    .put("tagIds", JSONArray(before.tagIds.toList().sorted()))
            )

            withContext(Dispatchers.Main.immediate) {
                access.handleTimeFenceEvents(
                    events = listOf(
                        TimeFenceEvent(
                            trigger = TimeFenceTrigger.ON_STOP,
                            sessionId = sessionId,
                            sessionTitle = displayTitle,
                            sessionTagIds = before.tagIds
                        )
                    ),
                    nowMs = endMs
                )
            }

            access.logUserEvent(
                action = "SESSION_STOP",
                entityType = "SESSION",
                entityId = sessionId,
                summary = ctx.getString(R.string.audit_session_stopped, displayTitle.ifBlank { sessionId.toString() }),
                payload = JSONObject()
                    .put("sessionId", sessionId)
                    .put("startMs", before.startMs)
                    .put("endMs", endMs)
                    .put("tagIds", JSONArray(before.tagIds.toList().sorted())),
                undoable = true
            )
        }

        access.advanceChainOnSessionStop(stoppedSessionId = sessionId, nowMs = endMs, context = ctx)
        access.scheduleSessionsRefresh(ctx, endMs)
        access.scheduleAutoBackup()
        access.persist()
    }

    private fun deriveSessionNameFromTags(tagIds: Set<Long>, tags: List<Tag>): String {
        if (tagIds.isEmpty()) return ""
        val tagsById = tags.associateBy { it.id }
        return tagIds.toList()
            .sorted()
            .mapNotNull { id -> tagsById[id]?.name?.trim()?.takeIf { it.isNotEmpty() } }
            .joinToString(" · ")
            .trim()
    }

    private fun buildAuthoritativeSessionCache(
        context: Context,
        tags: List<Tag>,
        persistedSnapshotTags: List<Tag> = emptyList(),
    ): AuthoritativeSessionCache? {
        return runCatching {
            val session = access.sessionCore(context)
            val chronologySessions = session.readAllSessions()
            val runningSessions = chronologySessions.filter { it.endMs == null && it.deletedAtMs == null }
            val requiredTagIds = buildSet<Long> {
                chronologySessions.forEach { addAll(it.tagIds) }
            }
            fun Tag.hasResolvedRuntimeName(): Boolean {
                val trimmed = name.trim()
                return trimmed.isNotEmpty() && trimmed != "tag_$id"
            }
            val merged = LinkedHashMap<Long, Tag>()
            persistedSnapshotTags.forEach { merged[it.id] = it }
            tags.forEach { tag ->
                val existing = merged[tag.id]
                val shouldOverride =
                    existing == null ||
                        tag.hasResolvedRuntimeName() ||
                        !existing.hasResolvedRuntimeName()
                if (shouldOverride) {
                    merged[tag.id] = tag
                }
            }
            val resolvedTags =
                if (requiredTagIds.isEmpty() || merged.isEmpty()) {
                    tags
                } else {
                    merged.values.toList()
                }
            val canonicalizedTags = normalizeTagsAgainstCanonicalDefinitions(
                tags = resolvedTags,
                canonicalTags = persistedSnapshotTags + tags,
            )

            normalizeAuthoritativeTagSessions(
                AuthoritativeSessionCacheBuilder.fromReadModel(
                    tags = canonicalizedTags,
                    chronologySessions = chronologySessions,
                    runningSessions = runningSessions,
                )
            )
        }.getOrNull()
    }

    private fun ensureAuthoritativeSessionCache(
        context: Context,
        snapshot: SnapshotStore.Snapshot,
        tags: List<Tag>,
    ): AuthoritativeSessionCache {
        val hasLegacySnapshotData = hasLegacyChronologySnapshotData(snapshot)
        val initial = buildAuthoritativeSessionCache(
            context = context,
            tags = tags,
            persistedSnapshotTags = snapshot.tags,
        )
        if (initial != null) {
            // Soft-deleting the last session must not resurrect the stale snapshot mirror
            // or trip the legacy-bootstrap guard. Missing canonical history still fails closed.
            val hasAuthoritativeChronology = initial.chronologySessions.isNotEmpty() ||
                initial.runningSessions.isNotEmpty() || access.sessionCore(context).hasSessionHistory()
            if (!hasAuthoritativeChronology && hasLegacySnapshotData) {
                val bootstrapped = bootstrapAuthoritativeSessionCacheFromSnapshot(
                    context = context,
                    snapshot = snapshot,
                    tags = tags,
                )
                if (bootstrapped != null) {
                    val hasBootstrappedChronology =
                        bootstrapped.chronologySessions.isNotEmpty() || bootstrapped.runningSessions.isNotEmpty()
                    requireNoLegacyRuntimeBootstrap(
                        hasAuthoritativeChronology = hasBootstrappedChronology,
                        hasLegacySnapshotData = hasLegacySnapshotData,
                    )
                    return bootstrapped
                }
            }
            requireNoLegacyRuntimeBootstrap(
                hasAuthoritativeChronology = hasAuthoritativeChronology,
                hasLegacySnapshotData = hasLegacySnapshotData,
            )
            return initial
        }
        val bootstrapped = bootstrapAuthoritativeSessionCacheFromSnapshot(
            context = context,
            snapshot = snapshot,
            tags = tags,
        )
        if (bootstrapped != null) {
            val hasBootstrappedChronology =
                bootstrapped.chronologySessions.isNotEmpty() || bootstrapped.runningSessions.isNotEmpty()
            requireNoLegacyRuntimeBootstrap(
                hasAuthoritativeChronology = hasBootstrappedChronology,
                hasLegacySnapshotData = hasLegacySnapshotData,
            )
            return bootstrapped
        }
        requireNoLegacyRuntimeBootstrap(
            hasAuthoritativeChronology = false,
            hasLegacySnapshotData = hasLegacySnapshotData,
        )
        return normalizeAuthoritativeTagSessions(
            AuthoritativeSessionCacheBuilder.fromReadModel(
                tags = tags,
                chronologySessions = emptyList(),
                runningSessions = emptyList(),
            )
        )
    }

    private fun bootstrapAuthoritativeSessionCacheFromSnapshot(
        context: Context,
        snapshot: SnapshotStore.Snapshot,
        tags: List<Tag>,
    ): AuthoritativeSessionCache? {
        if (!hasLegacyChronologySnapshotData(snapshot)) return null
        return runCatching {
            SessionMirrorCore.mirrorFromLegacySnapshot(
                context = context,
                tasks = snapshot.tasks,
                tags = tags,
                closedSessions = snapshot.closedSessions,
                nowMs = System.currentTimeMillis(),
            )
            buildAuthoritativeSessionCache(
                context = context,
                tags = tags,
                persistedSnapshotTags = snapshot.tags,
            )
        }.getOrNull()
    }

    private fun hasLegacyChronologySnapshotData(snapshot: SnapshotStore.Snapshot): Boolean {
        return snapshot.tasks.isNotEmpty() ||
            snapshot.closedSessions.isNotEmpty() ||
            snapshot.tagSessions.isNotEmpty() ||
            snapshot.activeSessionStart.isNotEmpty() ||
            snapshot.activeTagStart.isNotEmpty()
    }

    private fun normalizeAuthoritativeTagSessions(
        cache: AuthoritativeSessionCache,
    ): AuthoritativeSessionCache {
        val resolvedNamesById = cache.tags.associateBy({ it.id }, { it.name.trim() })
        val normalizedTagSessions = cache.tagSessions.map { record ->
            val resolvedName = resolvedNamesById[record.tagId]
            if (resolvedName.isNullOrEmpty() || resolvedName == "tag_${record.tagId}") {
                record
            } else {
                record.copy(tagName = resolvedName)
            }
        }
        return cache.copy(tagSessions = normalizedTagSessions)
    }

    private fun normalizeTagsAgainstCanonicalDefinitions(
        tags: List<Tag>,
        canonicalTags: List<Tag>,
    ): List<Tag> {
        if (tags.isEmpty() || canonicalTags.isEmpty()) return tags
        val canonicalNamesById = LinkedHashMap<Long, String>()
        canonicalTags.forEach { tag ->
            val trimmed = tag.name.trim()
            if (trimmed.isNotEmpty() && trimmed != "tag_${tag.id}") {
                canonicalNamesById[tag.id] = trimmed
            }
        }
        if (canonicalNamesById.isEmpty()) return tags
        return tags.map { tag ->
            val canonicalName = canonicalNamesById[tag.id] ?: return@map tag
            if (canonicalName == tag.name) tag else tag.copy(name = canonicalName)
        }
    }

    private fun AuthoritativeSessionCache.toSnapshotReadModel(tags: List<Tag>): SessionsSnapshotReadModel {
        val sessionTitlesById = (chronologySessions + runningSessions)
            .distinctBy { it.id }
            .associate { it.id to it.title }
        val runtime = SessionsRuntimeState(
            tasks = buildSessionOnlyRuntimeTasks(runningSessions),
            closedSessions = closedSessions,
            tagSessions = canonicalizeTaggedSessionRecords(
                tagSessions = tagSessions,
                tags = tags,
                sessionTitlesById = sessionTitlesById,
            ),
            chronologySessions = chronologySessions,
            runningSessions = runningSessions,
            activeTagTotalsMsByTagId = activeTagTotalsMsByTagId,
            runningMinStartByTagId = runningMinStartByTagId,
            tagTotalsMsByTagId = tagTotalsMsByTagId,
            tagLastUsedMsByTagId = tagLastUsedMsByTagId,
        )
        return SessionsSnapshotReadModel(
            runtimeState = runtime,
            runtimeSnapshot = buildRuntimeSnapshotFromRunningSessions(runningSessions),
            activeTagStartByTagId = activeTagStartByTagId,
            tags = tags,
        )
    }

    private fun Sequence<Triple<Long, Long, Long>>.sortedRuntimeActiveTags(): List<Triple<Long, Long, Long>> {
        return sortedWith(compareBy({ it.first }, { it.second }, { it.third })).toList()
    }

}
