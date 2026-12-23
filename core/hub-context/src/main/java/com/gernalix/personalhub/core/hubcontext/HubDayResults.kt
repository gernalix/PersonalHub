package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import com.gernalix.personalhub.contracts.database.CounterModes
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.hubCurrencyLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.LocalDate
import java.time.ZoneId

internal fun HubValue.day(): LocalDate? {
    if (field != "calendar.date") return null
    return (key as? HubValueKey.Field)?.value?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
}

/** A date refers to a record’s start, not an earlier interval that is merely still open. */
internal suspend fun HubTemporalProvider.readDay(
    start: Long, end: Long, add: (HubValueRecord) -> Boolean,
) {
    var cursor: String? = null
    val visited = hashSetOf<String>()
    do {
        currentCoroutineContext().ensureActive()
        val page = queryTemporal(HubTemporalQuery(start,end,200,cursor))
        for (row in page.records) {
            if (row.startMs !in start until end || row.moduleId == "wordpulse") continue
            val destination = row.entityRef ?: continue
            val owner = if (row.moduleId == "places" && row.source == "visit")
                HubEntityRef("places","visit","${row.stableId}/${destination.canonicalId}") else destination
            if (!add(HubValueRecord(owner,row.title,row.subtitle,row.startMs,destination))) return
        }
        cursor = page.nextCursor
        check(cursor == null || visited.add(cursor)) { "Non-advancing calendar cursor" }
    } while (cursor != null)
}

/** The host requests just one civil day on demand. The eligibility check stops at two different records. */
internal suspend fun HubValueBuilder.loadDay(
    context: Context, profile: String, date: LocalDate, original: HubValueIndex, checkOnly: Boolean,
) {
    val value = hubDay(date)
    val zone = ZoneId.systemDefault()
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    if (end <= start || profile != DatabaseProfiles.activeProfileId(context)) return
    fun full() = checkOnly && records.size >= 2
    fun include(row: HubValueRecord): Boolean {
        if (row.ref !in records && row.ref.moduleId != "wordpulse") record(row,listOf(value))
        return !full()
    }
    for (row in original.matches(value.key)) if (!include(row)) return
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    val limit = if (checkOnly) 2 else Int.MAX_VALUE
    // Additional typed facts without a timeline provider. Dates alone do not acquire a time of midnight.
    val query = """SELECT 'timer','quick_event_entry',canonical_id,title,timestamp_ms,'' FROM quick_event_entries
            WHERE deleted_at_ms IS NULL AND timestamp_ms>=? AND timestamp_ms<?
        UNION ALL SELECT 'since_when','counter',canonical_id,title,initial_timestamp,mode FROM since_when_counters
            WHERE initial_timestamp>=? AND initial_timestamp<?
        UNION ALL SELECT 'substances','stock',a.id,s.name,coalesce(nullif(a.timestamp_utc,0),a.timestamp_ms),s.canonical_id
            FROM stock_adjustments a JOIN substances s ON s.id=a.substance_id
            WHERE coalesce(nullif(a.timestamp_utc,0),a.timestamp_ms)>=? AND coalesce(nullif(a.timestamp_utc,0),a.timestamp_ms)<?
        UNION ALL SELECT 'substances','prescription',p.canonical_id,s.name,NULL,''
            FROM prescriptions p JOIN substances s ON s.id=p.substance_id WHERE p.prescription_epoch_day=?
        LIMIT ?"""
    db.query(query,arrayOf(start,end,start,end,start,end,date.toEpochDay(),limit.toLong())).use { c ->
        while (c.moveToNext()) {
            val ref = HubEntityRef(c.getString(0), c.getString(1), c.getString(2))
            val dest = if (ref.entityKind == "stock") HubEntityRef("substances","substance",c.getString(5)) else ref
            val group = if (ref.moduleId == "since_when") CounterModes.module(c.getString(5)) else ref.moduleId
            val description = when (ref.entityKind) {
                "prescription" -> context.getString(R.string.hub_value_prescription)
                "stock" -> context.getString(R.string.links_stock_change)
                else -> null
            }
            if (!include(HubValueRecord(ref,c.getString(3),description,if(c.isNull(4)) null else c.getLong(4),dest,group))) return
        }
    }
    for (provider in HubContextRuntime.temporalProviders()) {
        if (provider.moduleId == "wordpulse") continue
        try {
            provider.readDay(start,end,::include)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { incomplete = true }
        if (full()) return
    }
    for (source in HubContextRuntime.valueSources) {
        currentCoroutineContext().ensureActive()
        if (profile != DatabaseProfiles.activeProfileId(context)) return
        try {
            for (record in source.dated(context,profile,start,end,limit)) if (!include(record)) return
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { incomplete = true }
    }
    // Line items are subordinate to their transaction, never additional evidence that the date repeats.
    if (!checkOnly) db.query("""SELECT l.uuid,l.name,t.uuid,t.occurredAt,l.quantity,l.unitPrice,t.currency
        FROM finance_line_items l JOIN finance_transactions t ON t.id=l.transactionId
        WHERE t.occurredAt>=? AND t.occurredAt<?""",arrayOf(start,end)).use { c ->
        while (c.moveToNext()) {
            val tx = HubEntityRef("soldi","transaction",c.getString(2))
            if (tx !in records) continue
            include(HubValueRecord(HubEntityRef("soldi","line_item",c.getString(0)),c.getString(1),
                "${c.getString(4)} × ${c.getString(5)} ${hubCurrencyLabel(c.getString(6))}",c.getLong(3),tx))
        }
    }
}
