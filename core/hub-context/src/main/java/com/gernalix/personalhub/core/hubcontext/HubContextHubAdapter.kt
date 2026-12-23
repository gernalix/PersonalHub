package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubContextDao
import com.gernalix.personalhub.contracts.database.HubContextTitle
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubEntityAdapter
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubOpenTarget
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Existing Hub contexts are first-class anchors for shared links. */
class HubContextHubAdapter internal constructor(private val dao: HubContextDao) : HubEntityAdapter {
    constructor(context: Context) : this(PersonalHubDatabase.get(context.applicationContext).hubContextDao())

    override val moduleId = "hub"
    override val entityKind = "context"
    override val capabilities = setOf("contextual", "context")

    override suspend fun exists(canonicalId: String) = dao.context(canonicalId) != null
    override suspend fun lifecycle(canonicalId: String) =
        if (exists(canonicalId)) HubEntityLifecycle.ACTIVE else HubEntityLifecycle.DELETED

    override suspend fun summaries(canonicalIds: Set<String>): Map<String, HubEntitySummary> = buildMap {
        // Stay below SQLite's older bind parameter limit.
        for (ids in canonicalIds.chunked(900)) {
            for (row in dao.contextTitlesByIds(ids)) put(row.id, summary(row))
        }
    }

    override suspend fun search(query: String, limit: Int): List<HubEntitySummary> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        val needle = query.trim()
        if (needle.isEmpty()) return dao.contextTitlesByRecency(limit).map(::summary)

        // Kotlin's case-insensitive matching handles Unicode titles. Keep recency within each rank.
        val exact = mutableListOf<HubContextTitle>()
        val prefix = mutableListOf<HubContextTitle>()
        val substring = mutableListOf<HubContextTitle>()
        val coroutine = currentCoroutineContext()
        for (row in dao.contextTitlesByRecency(limit = -1)) {
            coroutine.ensureActive()
            val title = row.title.orEmpty()
            val matches = when (title.indexOf(needle, ignoreCase = true)) {
                -1 -> continue
                0 -> if (title.length == needle.length) exact else prefix
                else -> substring
            }
            if (matches.size < limit) matches.add(row)
            if (exact.size == limit) break
        }
        return sequenceOf(exact, prefix, substring).flatten().take(limit).map(::summary).toList()
    }

    override suspend fun openTarget(canonicalId: String): HubOpenTarget? =
        if (exists(canonicalId)) HubOpenTarget(HubDeepLinkContract.contextUri(canonicalId).toString()) else null

    private fun summary(row: HubContextTitle) =
        HubEntitySummary(HubEntityRef(moduleId, entityKind, row.id), row.title ?: "Context")
}
