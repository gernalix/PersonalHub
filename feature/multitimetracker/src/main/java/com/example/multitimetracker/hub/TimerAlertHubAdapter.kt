package com.example.multitimetracker.hub

import android.content.Context
import android.os.Looper
import com.example.multitimetracker.model.TimeFenceRule
import com.example.multitimetracker.persistence.SnapshotStore
import com.gernalix.personalhub.contracts.database.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Read-only binding for Timer's existing snapshot-backed alert rules. */
class TimerAlertHubAdapter(private val context: Context) : HubEntityAdapter {
    override val moduleId = "timer"
    override val entityKind = "alert"
    private val identities = com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule(context)
    private fun canonical(id: Long) = identities.canonicalId("snapshot.timeFenceRules", id)
    override val capabilities = setOf("alert", "contextual")
    // Binding a link can run inside Room's transaction. DatabaseGate is held by
    // that thread until commit, so moving the snapshot read to another thread
    // would leave the transaction waiting for its own lock. Move UI calls only.
    private suspend fun <T> readRules(block: (List<TimeFenceRule>) -> T): T {
        fun read() = block(SnapshotStore.load(context.applicationContext)
            ?.timeFenceRules.orEmpty().filterNot { it.isDeleted })
        return if (Looper.getMainLooper().isCurrentThread) withContext(Dispatchers.IO) { read() }
        else read()
    }

    override suspend fun exists(canonicalId: String) = readRules { rules ->
        rules.any { canonical(it.id) == canonicalId }
    }
    override suspend fun lifecycle(canonicalId: String) =
        if (exists(canonicalId)) HubEntityLifecycle.ACTIVE else HubEntityLifecycle.DELETED
    override suspend fun summaries(canonicalIds: Set<String>) = readRules { rules ->
        rules.filter { canonical(it.id) in canonicalIds }.associate {
            val id = canonical(it.id)
            id to HubEntitySummary(HubEntityRef(moduleId, entityKind, id), it.message)
        }
    }
    override suspend fun search(query: String, limit: Int) = readRules { rules ->
        rules.asSequence().filter { it.message.contains(query.trim(), ignoreCase = true) }.take(limit)
            .map { HubEntitySummary(HubEntityRef(moduleId, entityKind, canonical(it.id)), it.message) }.toList()
    }
    override suspend fun openTarget(canonicalId: String): HubOpenTarget? =
        if (exists(canonicalId)) HubOpenTarget(HubDeepLinkContract.moduleUri("timer").toString(),
            "com.example.multitimetracker.MainActivity") else null
}
