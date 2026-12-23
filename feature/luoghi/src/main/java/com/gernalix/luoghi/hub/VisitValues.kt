package com.gernalix.luoghi.hub

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.visits.VisitUiModel
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import java.util.Locale

private fun visitRef(session: String?, place: String) = HubEntityRef("places", "visit", "$session/$place")

// VisitMapper projects a linked Timer session into the timeline. Keep its one original identity.
internal fun visitRef(visit: VisitUiModel): HubEntityRef {
    val session = visit.sessionUuid
    return if (session != null && visit.stableId.startsWith("hub:")) HubEntityRef("timer", "session", session)
    else visitRef(session, visit.placeId)
}

private data class Event(val type: String, val stamp: Long, val source: String)
private fun readable(value: String) = value.lowercase(Locale.ROOT).replace('_',' ').replaceFirstChar(Char::uppercase)

internal suspend fun HubValueBuilder.loadVisitValues(
    context: Context, db: SupportSQLiteDatabase, places: Map<String, HubPlaceAddress>,
) {
    val sessions = linkedMapOf<Pair<String, String>, MutableList<Event>>()
    db.query("SELECT session_uuid,place_id,event_type,timestamp,source FROM place_events ORDER BY timestamp").use { c ->
        while (c.moveToNext()) sessions.getOrPut(c.getString(0) to c.getString(1)) { mutableListOf() }
            .add(Event(c.getString(2),c.getLong(3),c.getString(4)))
    }
    fun display(place: HubPlaceAddress) = place.name.ifBlank { place.address.ifBlank { context.getString(R.string.unnamed_place) } }
    fun duration(seconds: Long) = if (seconds % 60 == 0L) context.getString(R.string.links_minutes, seconds/60)
        else context.getString(R.string.links_seconds,seconds)
    val facts = HubContextRuntime.temporalFacts()
    val projected = facts.mapTo(hashSetOf()) { it.sessionId }
    val titles = facts.map { HubEntityRef("timer", "session", it.sessionId) }.distinct()
        .chunked(400).flatMap { HubContextRuntime.summaries(it).entries }.associate { it.key to it.value.label }
    for (fact in facts) {
        val place = places[fact.placeId] ?: continue
        val owner = HubEntityRef("timer", "session", fact.sessionId)
        val label = display(place)
        record(HubValueRecord(owner, titles[owner] ?: label, label, fact.startMs), buildList {
            add(HubValue("place", label, place.ref))
            add(hubField("visit.source", R.string.links_method, context.getString(R.string.links_timer_visit), "timer"))
            val seconds = fact.endMs?.takeIf { it > fact.startMs }?.let { (it - fact.startMs) / 1000 }
            if (seconds != null) add(hubField("visit.duration", R.string.links_visit_duration, duration(seconds),seconds.toString()))
            for (person in fact.people) add(HubValue("person", person.label, person.ref, captionRes = R.string.links_visit_person))
        })
    }
    for ((key, events) in sessions) {
        if (key.first in projected) continue
        val place = places[key.second] ?: continue
        val visit = visitRef(key.first, key.second)
        val start = events.singleOrNull { it.type == "CHECK_IN" }?.stamp
        val end = events.singleOrNull { it.type == "CHECK_OUT" }?.stamp
        val seconds = if (start != null && end != null && end > start) (end - start)/1000 else null
        record(HubValueRecord(visit,display(place), seconds?.let(::duration) ?: context.getString(R.string.links_visit),
            start ?: events.first().stamp, place.ref),buildList {
            add(HubValue("place",display(place),place.ref))
            if (seconds != null) add(hubField("visit.duration", R.string.links_visit_duration, duration(seconds),seconds.toString()))
            for (event in events) {
                val eventName = when (event.type) {
                    "CHECK_IN" -> R.string.history_check_in
                    "CHECK_OUT" -> R.string.history_check_out
                    else -> continue
                }
                add(hubField("visit.event", R.string.links_event,context.getString(eventName),event.type))
                val origin = when (event.source) {
                    "Luoghi" -> context.getString(R.string.links_manual)
                    "Luoghi geofence automatic" -> context.getString(R.string.links_automatic)
                    "Luoghi geofence confirmed" -> context.getString(R.string.links_confirmed)
                    else -> event.source
                }
                add(hubField("visit.source",R.string.links_method,origin,event.source))
            }
        })
    }
    // A cached route is an estimate, never evidence that a trip actually occurred.
    db.query("""SELECT r.id,r.origin_place_id,r.destination_place_id,r.travel_mode,r.provider,r.distance_meters,
        r.duration_seconds,r.computed_at FROM route_distance_cache r JOIN places a ON a.uuid=r.origin_place_id
        JOIN places b ON b.uuid=r.destination_place_id WHERE r.origin_latitude_snapshot=a.lat
        AND r.origin_longitude_snapshot=a.lon AND r.destination_latitude_snapshot=b.lat AND r.destination_longitude_snapshot=b.lon""").use { c ->
        while (c.moveToNext()) {
            val from = places[c.getString(1)] ?: continue
            val to = places[c.getString(2)] ?: continue
            val ref = HubEntityRef("places","trip",c.getString(0))
            val mode = c.getString(3)
            val metres = c.getLong(5)
            val seconds = c.getLong(6)
            val row = HubValueRecord(ref, "${display(from)} → ${display(to)}", context.getString(R.string.links_route),
                c.getLong(7),to.ref)
            record(row, listOf(
                hubField("trip.start", R.string.links_departure,display(from),from.ref.canonicalId),
                hubField("trip.end",R.string.links_destination,display(to),to.ref.canonicalId),
                hubField("trip.mode", R.string.links_transport, if (mode == "BICYCLE") context.getString(R.string.links_bike) else readable(mode),mode),
                hubField("trip.provider",R.string.links_provider,readable(c.getString(4)),c.getString(4)),
                hubField("trip.distance",R.string.links_distance,"$metres m",metres.toString()),
                hubField("trip.time",R.string.links_route_time,duration(seconds),seconds.toString()),
            ))
            link(from.ref,row)
            link(to.ref,row)
        }
    }
    db.query("SELECT id,started_at,coalesce(selected_place_id,matched_place_id),outcome FROM check_in_attempts").use { c ->
        while(c.moveToNext()) {
            val place = places[c.getString(2)]
            val id = HubEntityRef("places","attempt",c.getString(0))
            val label = if (c.getString(3)=="SUCCESS") context.getString(R.string.links_matched) else readable(c.getString(3))
            val row = HubValueRecord(id,place?.let(::display) ?: context.getString(R.string.links_checkin),
                "${context.getString(R.string.links_checkin_result)} · $label",c.getLong(1), place?.ref)
            record(row, listOf(hubField("visit.outcome",R.string.links_arrival,label,c.getString(3))))
            if (place != null) link(place.ref,row)
        }
    }
}

@Composable
internal fun SavedMovements(place: HubEntityRef) {
    val index = LocalHubValues.current.index
    val rows = remember(index,place) {
        index.matches(HubValueKey.Entity(place)).filter { it.ref.moduleId == "places" && it.ref.entityKind in setOf("trip","attempt") }
    }
    if (rows.isEmpty()) return
    var show by remember(place) { mutableStateOf(false) }
    TextButton(onClick={ show = !show }, contentPadding = PaddingValues(horizontal = 0.dp)) {
        Text(stringResource(if (show) com.gernalix.personalhub.core.hubcontext.R.string.hub_value_hide else R.string.links_routes))
    }
    if (show) rows.forEach { row ->
        Column(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(stringResource(if(row.ref.entityKind=="trip") R.string.links_route else R.string.links_checkin),
                style=MaterialTheme.typography.titleSmall)
            HubValueLine(index.fields(row.ref).filter { !it.personalTag })
            HubRecordTags(row.ref)
        }
    }
}
