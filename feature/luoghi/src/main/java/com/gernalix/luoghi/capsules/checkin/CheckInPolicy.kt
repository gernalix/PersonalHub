package com.gernalix.luoghi.capsules.checkin

import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceEventEntity

object CheckInPolicy {
    const val DEFAULT_RADIUS_M = 75.0
    private const val MAX_ACCURACY_ALLOWANCE_M = 50.0

    fun choosePlace(
        places: List<PlaceEntity>,
        location: LocationSample,
    ): CheckInMatchDecision {
        val candidates = places
            .filter { !it.archived }
            .mapNotNull { place ->
                val lat = place.lat ?: return@mapNotNull null
                val lon = place.lon ?: return@mapNotNull null
                val distance = GeoSearch.distanceMeters(location.latitude, location.longitude, lat, lon)
                if (distance <= matchThresholdM(place, location)) {
                    CheckInCandidate(place, distance)
                } else {
                    null
                }
            }
            .sortedWith(compareBy<CheckInCandidate> { it.distanceM }.thenBy { it.place.nickname.lowercase(java.util.Locale.ROOT) }.thenBy { it.place.uuid })

        if (candidates.isEmpty()) return CheckInMatchDecision.UnknownPlace
        if (candidates.size == 1) return CheckInMatchDecision.Matched(candidates.single())

        // A manual check-in must never guess between overlapping saved places.
        return CheckInMatchDecision.Ambiguous(candidates)
    }

    fun activeVisit(events: List<PlaceEventEntity>): PlaceEventEntity? {
        val (legacy, canonical) = events.partition { it.sessionUuid.isBlank() }
        val canonicalOpen = canonical.groupBy { it.sessionUuid }.values.asSequence()
            .filter { session -> session.none { it.eventType == PlaceEventTypes.CHECK_OUT } }
            .mapNotNull { session ->
                session.asSequence().filter { it.eventType == PlaceEventTypes.CHECK_IN }
                    .minWithOrNull(compareBy<PlaceEventEntity> { it.timestamp }.thenBy { it.id })
            }
            .maxWithOrNull(compareBy<PlaceEventEntity> { it.timestamp }.thenBy { it.sessionUuid })
        val legacyOpen = groupLegacyVisitEvents(legacy).lastOrNull()
            ?.takeIf { eventsInVisit -> eventsInVisit.all { it.eventType == PlaceEventTypes.CHECK_IN } }
            ?.first()
        return legacyOpen?.takeIf { canonicalOpen == null || it.timestamp > canonicalOpen.timestamp } ?: canonicalOpen
    }

    fun effectiveRadiusM(place: PlaceEntity): Double =
        place.radiusM?.takeIf { it > 0.0 } ?: DEFAULT_RADIUS_M

    internal fun matchThresholdM(place: PlaceEntity, location: LocationSample): Double =
        effectiveRadiusM(place) + accuracyAllowanceM(location)

    private fun accuracyAllowanceM(location: LocationSample): Double =
        location.accuracyM
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.coerceAtMost(MAX_ACCURACY_ALLOWANCE_M)
            ?: 0.0
}

/** Pair unkeyed rows in chronological order, following the single open visit from the legacy timeline. */
internal fun groupLegacyVisitEvents(events: List<PlaceEventEntity>): List<List<PlaceEventEntity>> {
    val ordered = events.sortedWith(compareBy<PlaceEventEntity> { it.timestamp }.thenBy { it.id }.thenBy { it.eventUuid })
    val groups = mutableListOf<List<PlaceEventEntity>>()
    val open = mutableListOf<PlaceEventEntity>()
    for (event in ordered) {
        when (event.eventType) {
            PlaceEventTypes.CHECK_IN -> open += event
            PlaceEventTypes.CHECK_OUT -> {
                val start = open.firstOrNull()
                if (start != null && start.placeId == event.placeId && event.timestamp > start.timestamp) {
                    groups += open + event
                    open.clear()
                } else {
                    groups += listOf(event)
                }
            }
            else -> groups += listOf(event)
        }
    }
    if (open.isNotEmpty()) groups += open
    return groups
}
