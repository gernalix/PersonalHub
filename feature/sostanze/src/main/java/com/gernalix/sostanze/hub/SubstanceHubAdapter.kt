package com.gernalix.sostanze.hub

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.identity.CanonicalIdentityCapsule
import androidx.sqlite.db.SimpleSQLiteQuery
import com.gernalix.personalhub.contracts.database.*
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.IntakeHubView
import com.gernalix.sostanze.data.doseLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

class SubstanceHubAdapter(private val context: Context) : HubEntityAdapter {
    override val moduleId = "substances"
    override val entityKind = "substance"
    override val capabilities = setOf("substance", "health")
    private val identities = CanonicalIdentityCapsule(context)
    private fun local(id: String) = identities.localKey("$moduleId/$entityKind", id)?.toLongOrNull()
    private val dao get() = PersonalHubDatabase.get(context).dao()
    private val database get() = PersonalHubDatabase.get(context)

    override suspend fun exists(canonicalId: String) = local(canonicalId)?.let { dao.substanceById(it) } != null
    override suspend fun lifecycle(canonicalId: String) = when (local(canonicalId)?.let { dao.substanceById(it) }?.archived) {
        null -> HubEntityLifecycle.DELETED
        true -> HubEntityLifecycle.ARCHIVED
        false -> HubEntityLifecycle.ACTIVE
    }
    override suspend fun summaries(canonicalIds: Set<String>) = if (canonicalIds.isEmpty()) emptyMap() else
        dao.substancesByIds(canonicalIds.mapNotNull(::local)).associate { it.canonicalId to it.summary() }
    override suspend fun search(query: String, limit: Int) = dao.searchSubstances(query.trim(), limit.coerceIn(1, 100)).map { it.summary() }
    override suspend fun openTarget(canonicalId: String) = HubOpenTarget(HubDeepLinkContract.moduleUri("substances", "substanceId" to canonicalId).toString(), "com.gernalix.sostanze.MainActivity")

    override suspend fun sinceWhenSource(canonicalId: String): SinceWhenSourceDescriptor? = withContext(Dispatchers.IO) {
        val substanceId = local(canonicalId) ?: return@withContext null
        readSinceWhenSources(substanceId)[substanceId]
    }

    internal suspend fun sinceWhenSources(substanceId: Long? = null): Map<Long, SinceWhenSourceDescriptor> =
        withContext(Dispatchers.IO) { readSinceWhenSources(substanceId) }

    private fun readSinceWhenSources(substanceId: Long?): Map<Long, SinceWhenSourceDescriptor> {
        val selection = if (substanceId == null) "" else "WHERE substance.id = ?"
        val args = if (substanceId == null) emptyArray() else arrayOf(substanceId)
        val query = SimpleSQLiteQuery(
            """
            SELECT substance.id, substance.canonical_id, substance.name,
                   (SELECT MIN(activity.occurred_at)
                    FROM hub_activity_log AS activity
                    WHERE activity.module_id = 'substances'
                      AND activity.entity_kind = 'substance'
                      AND activity.entity_id IN (CAST(substance.id AS TEXT), substance.canonical_id)
                      AND activity.action = 'substance_created')
            FROM substances AS substance
            $selection
            """.trimIndent(),
            args,
        )
        val label = context.getString(com.gernalix.sostanze.R.string.since_when_added_to_ph)
        return database.openHelper.readableDatabase.query(query).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val sources = if (cursor.isNull(3)) emptyList() else
                        listOf(SinceWhenTimestampSource("added_at", label, cursor.getLong(3), isDefault = true))
                    put(cursor.getLong(0), SinceWhenSourceDescriptor(
                        entityType = "$moduleId/$entityKind",
                        entityId = cursor.getString(1),
                        defaultCounterTitle = cursor.getString(2),
                        timestampSources = sources,
                    ))
                }
            }
        }
    }

    private fun SubstanceEntity.summary() = HubEntitySummary(
        HubEntityRef(moduleId, entityKind, canonicalId), name,
        "$dosePerIntake $doseUnit · $stockCurrent $stockUnit",
        if (archived) HubEntityLifecycle.ARCHIVED else HubEntityLifecycle.ACTIVE,
    )
}

class SubstanceIntakeHubAdapter(private val context: Context) : HubEntityAdapter, HubTemporalProvider {
    override val moduleId = "substances"
    override val entityKind = "intake"
    override val capabilities = setOf("health", "intake", "time_point")
    private val database get() = PersonalHubDatabase.get(context)
    private val identities = CanonicalIdentityCapsule(context)
    private fun local(id: String) = identities.localKey("$moduleId/$entityKind", id)?.toLongOrNull()
    private val dao get() = database.dao()

    override suspend fun exists(canonicalId: String) = local(canonicalId)?.let { dao.intakeById(it) } != null
    override suspend fun lifecycle(canonicalId: String) = if (exists(canonicalId)) HubEntityLifecycle.ACTIVE else HubEntityLifecycle.DELETED
    override suspend fun summaries(canonicalIds: Set<String>) = dao.intakeHubViews(canonicalIds.mapNotNull(::local)).associate { it.intake.canonicalId to it.summary() }
    override suspend fun search(query: String, limit: Int) = dao.searchIntakeHubViews(query.trim(), limit.coerceIn(1, 100)).map { it.summary() }
    override suspend fun openTarget(canonicalId: String): HubOpenTarget? = if (!exists(canonicalId)) null else
        HubOpenTarget(HubDeepLinkContract.moduleUri("substances", "intakeId" to canonicalId).toString(), "com.gernalix.sostanze.MainActivity")

    override suspend fun queryTemporal(query: HubTemporalQuery): HubTemporalPage = withContext(Dispatchers.IO) {
        val decoded = decodeHubTemporalCursor(query.cursor)
        val cursorId = decoded?.stableId?.let(::local)
        val cursor = decoded?.takeIf { cursorId != null }
        val args = mutableListOf<Any?>(query.fromMs, query.toMs)
        val cursorClause = if (cursor != null) {
            args += cursor.sortMs
            args += cursor.sortMs
            args += cursorId
            "AND (i.timestamp_ms < ? OR (i.timestamp_ms = ? AND i.id < ?))"
        } else ""
        args += query.limit + 1
        val sql = """
            SELECT i.id, i.timestamp_ms, s.name, i.dose, i.dose_unit, i.quantity
            FROM intake_events i
            JOIN substances s ON s.id = i.substance_id
            WHERE i.timestamp_ms >= ? AND i.timestamp_ms < ?
              $cursorClause
            ORDER BY i.timestamp_ms DESC, i.id DESC
            LIMIT ?
        """.trimIndent()
        val rows = database.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val timestampMs = c.getLong(1)
                    val name = c.getString(2)
                    val dose = c.getDouble(3)
                    val unit = c.getString(4)
                    add(
                        HubTemporalRecord(
                            moduleId,
                            entityKind,
                            identities.canonicalId("intake_events", id),
                            HubTemporalKind.POINT,
                            timestampMs,
                            title = name,
                            subtitle = doseLabel(dose, c.getDouble(5), unit),
                            entityRef = HubEntityRef(moduleId, entityKind, identities.canonicalId("intake_events", id)),
                        ),
                    )
                }
            }
        }
        val page = rows.take(query.limit)
        HubTemporalPage(
            page,
            if (rows.size > query.limit) page.lastOrNull()?.let { encodeHubTemporalCursor(it.startMs, it.stableId) } else null,
        )
    }

    private fun IntakeHubView.summary() = HubEntitySummary(HubEntityRef(moduleId, entityKind, intake.canonicalId), substanceName, intake.doseLabel, attributes = mapOf("time_ms" to intake.timestampMs.toString()))
}

class PrescriptionHubAdapter(private val context: Context) : HubEntityAdapter {
    override val moduleId = "substances"
    override val entityKind = "prescription"
    override val capabilities = setOf("health", "prescription", "contextual")
    private val identities = CanonicalIdentityCapsule(context)
    private fun local(id: String) = identities.localKey("$moduleId/$entityKind", id)?.toLongOrNull()
    private val dao get() = PersonalHubDatabase.get(context).dao()

    override suspend fun exists(canonicalId: String) = local(canonicalId)?.let { dao.prescriptionById(it) } != null
    override suspend fun lifecycle(canonicalId: String) =
        if (exists(canonicalId)) HubEntityLifecycle.ACTIVE else HubEntityLifecycle.DELETED

    override suspend fun summaries(canonicalIds: Set<String>): Map<String, HubEntitySummary> =
        canonicalIds.mapNotNull { raw ->
            val prescription = local(raw)?.let { dao.prescriptionById(it) } ?: return@mapNotNull null
            val substance = dao.substanceById(prescription.substanceId) ?: return@mapNotNull null
            raw to HubEntitySummary(HubEntityRef(moduleId, entityKind, raw), substance.name,
                "${prescription.doseMg} mg")
        }.toMap()

    override suspend fun search(query: String, limit: Int): List<HubEntitySummary> {
        val rows = dao.observePrescriptions().first()
        return summaries(rows.map { it.canonicalId }.toSet()).values
            .filter { it.label.contains(query.trim(), ignoreCase = true) }.take(limit)
    }

    override suspend fun openTarget(canonicalId: String): HubOpenTarget? =
        if (exists(canonicalId)) HubOpenTarget(HubDeepLinkContract.moduleUri("substances", "prescriptionId" to canonicalId).toString(),
            "com.gernalix.sostanze.MainActivity") else null
}
