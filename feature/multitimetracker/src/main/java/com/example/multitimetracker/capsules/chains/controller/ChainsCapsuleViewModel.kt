// v336
package com.example.multitimetracker.capsules.chains.controller

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.multitimetracker.R
import com.example.multitimetracker.SingleSubmitGuard
import com.example.multitimetracker.capsules.alerts.public.TimeFenceEvent
import com.example.multitimetracker.capsules.chains.public.ChainDefinitionChange
import com.example.multitimetracker.capsules.chains.public.ChainsSnapshot
import com.example.multitimetracker.capsules.chains.public.ChainTransitionPolicy
import com.example.multitimetracker.capsules.chains.state.ChainsHostState
import com.example.multitimetracker.capsules.chains.state.ChainsUiState
import com.example.multitimetracker.capsules.system.CapsuleRuntimeChange
import com.example.multitimetracker.capsules.system.CapsuleRuntimeParticipant
import com.example.multitimetracker.capsules.system.ChainsCapsuleAccess
import com.example.multitimetracker.chainSubmitKey
import com.example.multitimetracker.model.ActiveChainRun
import com.example.multitimetracker.model.TaskChain
import com.example.multitimetracker.model.TaskChainStep
import com.example.multitimetracker.model.TimeFenceTrigger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import org.json.JSONObject

class ChainsCapsuleViewModel(
    private val access: ChainsCapsuleAccess
) : ViewModel(), CapsuleRuntimeParticipant {
    override val capsuleId: String = "chains"
    private val chainSubmitGuard = SingleSubmitGuard()
    private val liveSnapshot = MutableStateFlow(ChainsSnapshot.EMPTY)

    val uiState: StateFlow<ChainsUiState> = combine(
        access.hostStateFlow(),
        liveSnapshot,
    ) { host, live ->
        buildUiState(host = host, snapshot = live)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        buildUiState(host = access.hostStateFlow().value, snapshot = ChainsSnapshot.EMPTY),
    )

    override fun onCapsuleRuntimeChanged(context: Context?, change: CapsuleRuntimeChange) = Unit

    fun snapshot(): ChainsSnapshot = liveSnapshot.value

    fun replaceSnapshot(snapshot: ChainsSnapshot) {
        liveSnapshot.value = snapshot
    }

    private fun changeDefinition(change: ChainDefinitionChange) {
        if (access.blockWriteIfNeeded() || access.appContextOrNull() == null) return
        access.launchIo("change chain definition") { access.changeChainDefinition(change) }
    }

    fun addChain(name: String, steps: List<TaskChainStep> = emptyList()) {
        if (access.blockWriteIfNeeded()) return
        val nm = name.trim().ifBlank { access.appContextOrNull()?.getString(R.string.nuova_catena) ?: return }
        if (!chainSubmitGuard.tryAccept(chainSubmitKey(nm, steps))) return
        changeDefinition(ChainDefinitionChange.Create(nm, steps))
    }
    fun updateChain(chainId: Long, name: String, steps: List<TaskChainStep>) = changeDefinition(ChainDefinitionChange.Update(chainId, name, steps))
    fun deleteChain(chainId: Long) = changeDefinition(ChainDefinitionChange.Delete(chainId))
    fun restoreChain(chainId: Long) = changeDefinition(ChainDefinitionChange.Restore(chainId))
    fun purgeChain(chainId: Long) = changeDefinition(ChainDefinitionChange.Purge(chainId))
    fun purgeAllDeletedChains() = changeDefinition(ChainDefinitionChange.PurgeDeleted)

    fun startChain(chainId: Long) {
        if (access.blockWriteIfNeeded()) return
        access.requireSessionOnlyMode()
        val now = System.currentTimeMillis()
        if (access.appContextOrNull() == null) return
        access.launchIo("start chainId=$chainId") { access.startChainRun(chainId, now) }
    }

    fun stopChainRun() {
        if (access.blockWriteIfNeeded()) return
        val expected = snapshot().activeChainRun ?: return
        access.launchIo("stop chain") { access.stopChainRun(expected) }
    }

    suspend fun advanceOnSessionStop(stoppedSessionId: Long, nowMs: Long, context: Context) {
        val run = snapshot().activeChainRun ?: return
        if (run.currentSessionId != stoppedSessionId) return

        val cur = snapshot()
        val chain = cur.chains.firstOrNull { it.id == run.chainId && !it.isDeleted } ?: return

        val nextIndex = run.stepIndex + 1
        val nextStep = chain.steps.getOrNull(nextIndex)
        if (nextStep == null) {
            liveSnapshot.update { it.copy(activeChainRun = null) }
            access.logUserEvent(
                action = "CHAIN_COMPLETE",
                entityType = "CHAIN",
                entityId = chain.id,
                summary = context.getString(R.string.audit_chain_completed, chain.name.ifBlank { chain.id.toString() }),
                payload = JSONObject().put("chainId", chain.id).put("name", chain.name),
                undoable = false
            )
            return
        }

        val derivedName = deriveStepName(nextStep, fallback = "Step ${nextIndex + 1}")
        val session = access.sessionCore(context)
        val newSessionId = session.insertSession(
            title = derivedName,
            startMs = nowMs,
            endMs = null,
            tagIds = nextStep.tagIds
        )

        liveSnapshot.update {
            it.copy(
                activeChainRun = run.copy(stepIndex = nextIndex, currentSessionId = newSessionId)
            )
        }

        access.handleTimeFenceEvents(
            events = listOf(
                TimeFenceEvent(
                    trigger = TimeFenceTrigger.ON_START,
                    sessionId = newSessionId,
                    sessionTitle = derivedName,
                    sessionTagIds = nextStep.tagIds
                )
            ),
            nowMs = nowMs
        )

        access.logUserEvent(
            action = "CHAIN_ADVANCE",
            entityType = "CHAIN",
            entityId = chain.id,
            summary = context.getString(R.string.audit_chain_advanced, chain.name.ifBlank { chain.id.toString() }, nextIndex + 1),
            payload = JSONObject().put("chainId", chain.id).put("stepIndex", nextIndex).put("sessionId", newSessionId),
            undoable = false
        )
    }

    private fun deriveStepName(step: TaskChainStep, fallback: String): String {
        return ChainTransitionPolicy.stepTitle(step, uiState.value.tags, fallback)
    }

    private fun buildUiState(host: ChainsHostState, snapshot: ChainsSnapshot): ChainsUiState {
        return ChainsUiState(
            tags = host.tags,
            chains = snapshot.chains,
            activeChainRun = snapshot.activeChainRun,
            isReadOnly = host.isReadOnly,
        )
    }
}
