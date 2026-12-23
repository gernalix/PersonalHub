package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import android.content.Intent
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.contracts.database.HubEntityLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.hubCurrencyLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** Optional feature-owned sources, e.g. the private notification archive. No persistent mirror. */
interface HubValueSource {
    val changes: Flow<Unit>? get() = null
    /** Rows whose original timestamp falls in [start, end). No cross-profile caches. */
    fun dated(context: Context, profile: String, start: Long, end: Long, limit: Int): List<HubValueRecord> = emptyList()
    fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder)
    fun intent(context: Context, profile: String, ref: HubEntityRef): Intent? = null
}

private inline fun HubValueBuilder.readSource(read: () -> Unit) {
    try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        incomplete = true
    }
}

private data class Edge(val owner: HubEntityRef, val target: HubEntityRef)

private fun SupportSQLiteDatabase.edges(): List<Edge> = query("""
    SELECT b.module_id,b.entity_kind,b.canonical_id,t.module_id,t.entity_kind,t.canonical_id
    FROM hub_context_members m JOIN hub_entity_bindings b ON b.id=m.entity_id
    JOIN hub_context_members n ON n.context_id=m.context_id AND n.entity_id!=m.entity_id
    JOIN hub_entity_bindings t ON t.id=n.entity_id
    WHERE b.lifecycle!='DELETED' AND t.lifecycle!='DELETED'
      AND b.module_id != 'wordpulse' AND NOT (b.module_id='hub' AND b.entity_kind='resource')
      AND (
        (t.module_id='hub' AND t.entity_kind='resource' AND b.module_id NOT IN ('hub','tags'))
        OR (t.module_id IN ('people','places','substances','timer','since_when','soldi')
            AND t.entity_kind NOT IN ('alert','chain','event')
            AND (m.role='anchor' OR NOT EXISTS (
                SELECT 1 FROM hub_context_members a WHERE a.context_id=m.context_id AND a.role='anchor')))
      )
""".trimIndent()).use { c ->
    buildList {
        while (c.moveToNext()) add(Edge(HubEntityRef(c.getString(0), c.getString(1), c.getString(2)),
            HubEntityRef(c.getString(3), c.getString(4), c.getString(5))))
    }
}

/** Read assignments once after resolving related rows. Only pull tag peers for visible owners. */
private suspend fun HubValueBuilder.includeTags(db: SupportSQLiteDatabase, targets: Set<HubEntityRef>) {
    val assignments = mutableListOf<Pair<HubEntityRef, HubValue>>()
    val wanted = targets.filterTo(mutableSetOf()) { it.moduleId == "tags" }
    db.query("""
        SELECT b.module_id,b.entity_kind,b.canonical_id,t.id,t.name
        FROM hub_tag_assignments a JOIN hub_entity_bindings b ON b.id=a.target_binding_id
        JOIN hub_tags t ON t.id=a.tag_id WHERE b.module_id != 'wordpulse' AND t.kind='FREE' AND a.provenance!='automatic' AND b.lifecycle!='DELETED'
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val owner = HubEntityRef(c.getString(0), c.getString(1), c.getString(2))
            val tag = HubEntityRef("tags", "tag", c.getString(3))
            if (owner in records || owner in targets) wanted += tag
            assignments += owner to HubValue("tag", c.getString(4), tag, true)
        }
    }
    if (wanted.isEmpty()) return
    val peers = assignments.asSequence().filter { it.second.ref in wanted }.map { it.first }.toSet() - records.keys
    resolveValues(peers).values.forEach { record(it) }
    for ((owner, value) in assignments) {
        if (owner in records || owner in targets) add(owner, value)
    }
}

private suspend fun HubValueBuilder.resolveValues(refs: Collection<HubEntityRef>): Map<HubEntityRef, HubValueRecord> {
    if (refs.isEmpty()) return emptyMap()
    val result = mutableMapOf<HubEntityRef, HubValueRecord>()
    val supported = HubContextRuntime.adapters().mapTo(mutableSetOf()) { it.moduleId to it.entityKind }
    for ((type, group) in refs.distinct().groupBy { it.moduleId to it.entityKind }) {
        if (type !in supported) continue
        for (batch in group.chunked(400)) readSource {
            HubContextRuntime.summaries(batch).forEach { (ref, summary) ->
                if (summary.lifecycle != HubEntityLifecycle.DELETED && !WorkflowyLinkPolicy.isWorkflowyResource(summary)) {
                    result[ref] = HubValueRecord(ref, summary.label, summary.description,
                        summary.attributes["start_ms"]?.toLongOrNull())
                }
            }
        }
    }
    return result
}

/** Resolve explicit links by binding and canonical FK, never by label. The current module owns its fields. */
internal suspend fun HubValueBuilder.includeSharedValues(context: Context, profile: String) {
    // Raw archive rows belong to a separate store. They have no Room binding or inferred People link.
    if (records.isEmpty()) {
        val requested = references
        if (requested.isEmpty()) return
        if (requested.all { it.moduleId == "notifications" && it.entityKind in setOf("event", "message", "conversation") }) {
            for (source in HubContextRuntime.valueSources) readSource { source.contribute(context, profile, requested, this) }
            return
        }
    }
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    val owners = records.keys.toSet()
    val edges = db.edges()
    val localTargets = edges.asSequence().filter { it.owner in owners }
        .map { it.target }.toSet()
    val labels = resolveValues(localTargets - owners)
    for ((owner, target) in edges) {
        if (owner !in owners) continue
        val match = records[target] ?: labels[target] ?: continue
        add(owner, HubValue("linked", match.title, target))
    }
    val targets = references + owners.filter { it.moduleId in setOf("people", "places", "substances", "soldi", "timer", "shipments") }
    if (targets.isEmpty()) {
        if (owners.isNotEmpty()) includeTags(db, owners)
        return
    }
    val modules = targets.mapTo(mutableSetOf()) { it.moduleId }
    if ("people" in modules || "places" in modules) readSource {
        db.query("""
            SELECT t.uuid,coalesce(nullif(t.person_canonical_id,''),p.public_id),t.placeId,
                n.name,t.amount,t.currency,t.occurredAt
            FROM finance_transactions t LEFT JOIN finance_titles n ON n.id=t.titleId
            LEFT JOIN contacts p ON p.id=t.personId AND p.deleted_at IS NULL
            WHERE t.person_canonical_id IS NOT NULL OR t.personId IS NOT NULL OR t.placeId IS NOT NULL
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val person = c.getString(1)?.let { HubEntityRef("people", "person", it) }
                val place = c.getString(2)?.let { HubEntityRef("places", "place", it) }
                if (person !in targets && place !in targets) continue
                val row = HubValueRecord(HubEntityRef("soldi", "transaction", c.getString(0)),
                    c.getString(3)?.takeIf(String::isNotBlank) ?: context.getString(R.string.hub_value_tx),
                    "${c.getString(4)} ${hubCurrencyLabel(c.getString(5))}", c.getLong(6))
                if (person != null && person in targets) link(person, row)
                if (place != null && place in targets) link(place, row)
            }
        }
    }
    if ("people" in modules || "soldi" in modules || "substances" in modules) readSource {
        db.query("""
            SELECT p.canonical_id,coalesce(nullif(p.doctor_canonical_id,''),d.public_id),
                coalesce(nullif(p.transaction_canonical_id,''),t.uuid),s.canonical_id,s.name,p.prescription_epoch_day
            FROM prescriptions p JOIN substances s ON s.id=p.substance_id
            LEFT JOIN contacts d ON d.id=p.doctor_contact_id AND d.deleted_at IS NULL
            LEFT JOIN finance_transactions t ON t.id=p.finance_transaction_id
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val row = HubValueRecord(HubEntityRef("substances", "prescription", c.getString(0)), c.getString(4),
                    context.getString(R.string.hub_value_prescription) + " · " + java.time.LocalDate.ofEpochDay(c.getLong(5)))
                listOfNotNull(c.getString(1)?.let { HubEntityRef("people", "person", it) },
                    c.getString(2)?.let { HubEntityRef("soldi", "transaction", it) },
                    HubEntityRef("substances", "substance", c.getString(3))).filter(targets::contains).forEach { link(it, row) }
            }
        }
    }
    if ("substances" in modules) readSource {
        db.query("""
            SELECT s.canonical_id,s.name,i.canonical_id,i.dose,i.dose_unit,coalesce(nullif(i.timestamp_utc,0),i.timestamp_ms) FROM intake_events i
            JOIN substances s ON s.id=i.substance_id
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val ref = HubEntityRef("substances", "substance", c.getString(0))
                if (ref in targets && HubEntityRef("substances", "intake", c.getString(2)) !in owners)
                    link(ref, HubValueRecord(HubEntityRef("substances", "intake", c.getString(2)),
                    c.getString(1), "${c.getString(3)} ${c.getString(4)}", c.getLong(5)))
            }
        }
        db.query("""
            SELECT s.canonical_id,s.name,a.id,a.delta,s.stock_unit,coalesce(nullif(a.timestamp_utc,0),a.timestamp_ms) FROM stock_adjustments a
            JOIN substances s ON s.id=a.substance_id
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val ref = HubEntityRef("substances", "substance", c.getString(0))
                if (ref in targets) link(ref, HubValueRecord(HubEntityRef("substances", "stock", c.getString(2)),
                    c.getString(1), context.getString(R.string.hub_value_stock, c.getString(3), c.getString(4)), c.getLong(5), ref))
            }
        }
    }
    readSource {
        db.query("""
            SELECT canonical_id,title,source_entity_type,source_entity_id,mode,initial_timestamp FROM since_when_counters
            WHERE source_entity_id IS NOT NULL AND source_entity_type IS NOT NULL AND mode IN ('SINCE_WHEN','COUNTDOWN')
        """.trimIndent()).use { c ->
            while (c.moveToNext()) {
                val kind = c.getString(2)
                val target = HubEntityRef(kind.substringBefore('/'), kind.substringAfter('/'), c.getString(3))
                if (target in targets) link(target, HubValueRecord(HubEntityRef("since_when", "counter", c.getString(0)),
                    c.getString(1), at = c.getLong(5), groupModule = CounterModes.module(c.getString(4))))
            }
        }
    }
    for (source in HubContextRuntime.valueSources) readSource { source.contribute(context, profile, targets, this) }
    val relevant = edges.filter { it.target in targets }
    val others = resolveValues(relevant.map { it.owner }.toSet() - records.keys)
    for ((owner, target) in relevant) (records[owner] ?: others[owner])?.let { link(target, it) }
    includeTags(db, targets)
}
