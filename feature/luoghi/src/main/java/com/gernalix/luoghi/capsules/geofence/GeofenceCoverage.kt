package com.gernalix.luoghi.capsules.geofence

import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.location.isUsableForCoverage
import com.gernalix.luoghi.capsules.places.GeoSearch

internal object GeofenceCoverage {
    const val MAX_GEOFENCES = 100
    const val SLOT_HYSTERESIS_M = 100.0

    data class Candidate(
        val id: String,
        val latitude: Double,
        val longitude: Double,
        val radiusM: Float,
        val updatedAt: Long,
    )

    data class Selection(
        val orderedIds: List<String>,
        val distancesToEdge: Map<String, Double>,
        val confidentlyInside: Set<String>,
        val placeLimit: Int,
        val renewalRadiusM: Float?,
    )

    fun select(
        candidates: List<Candidate>, anchor: LocationSample?, retained: Set<String>, active: String?,
    ): Selection {
        val distances = anchor?.let { here ->
            candidates.associate { zone ->
                zone.id to (GeoSearch.distanceMeters(here.latitude, here.longitude, zone.latitude, zone.longitude) - zone.radiusM)
            }
        }.orEmpty()
        val uncertainty = anchor?.accuracyM?.takeIf { it in 0.1..300.0 }
        val inside = if (uncertainty == null) emptySet() else
            distances.asSequence().filter { it.value <= -uncertainty }.mapTo(hashSetOf()) { it.key }
        val ordered = candidates.sortedWith(
            compareByDescending<Candidate> { it.id == active }
                // A dwell clock cannot start for an unregistered place we are already inside.
                // Keep the retention bonus within each confidence tier.
                .thenByDescending { it.id in inside }
                .thenBy { zone ->
                    val edge = distances[zone.id] ?: 0.0
                    if (anchor != null && zone.id in retained) edge - SLOT_HYSTERESIS_M else edge
                }
                .thenByDescending { it.updatedAt }
                .thenBy { it.id }
        ).map { it.id }
        val limit = if (anchor == null) MAX_GEOFENCES else MAX_GEOFENCES - 1
        val radius = anchor?.let { here ->
            ordered.asSequence().drop(limit).minOfOrNull(distances::getValue)
                ?.let { coverageRadiusM(it, here.accuracyM) }
        }
        return Selection(ordered, distances, inside, limit, radius)
    }

    fun coverageRadiusM(nearestOmittedEdge: Double, accuracyM: Double?): Float {
        val margin = (300.0 + (accuracyM ?: 0.0)).coerceAtMost(600.0)
        return (nearestOmittedEdge - margin).coerceIn(200.0, 1_000.0).toFloat()
    }

    fun distanceBetween(a: LocationSample, b: LocationSample): Double =
        GeoSearch.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)

    /**
     * Fresh, reliable fixes can repair a missed technical EXIT. A delayed native
     * boundary callback can still request renewal with a fresher anchor.
     */
    fun shouldRecenterForFix(
        anchor: LocationSample?, radius: Double?, sample: LocationSample, now: Long, nativeBoundary: Boolean,
    ): Boolean {
        if (!GeoSearch.validCoordinates(sample.latitude, sample.longitude) ||
            now - sample.capturedAt !in 0L until 30 * 60_000L) return false
        if (!nativeBoundary && !sample.isUsableForCoverage(now)) return false
        if (anchor == null || radius == null) return true
        if (sample.capturedAt <= anchor.capturedAt) return false
        val distance = distanceBetween(anchor, sample)
        return if (nativeBoundary) {
            val uncertainty = sample.accuracyM?.takeIf { it in 0.0..100.0 } ?: 0.0
            distance + uncertainty >= radius
        } else {
            // Begin renewal early on the lower bound of displacement.
            val threshold = maxOf(150.0, radius - minOf(150.0, radius / 4))
            distance - requireNotNull(sample.accuracyM) >= threshold
        }
    }
}
