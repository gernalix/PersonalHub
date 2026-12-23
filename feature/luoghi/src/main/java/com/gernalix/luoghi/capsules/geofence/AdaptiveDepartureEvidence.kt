package com.gernalix.luoghi.capsules.geofence

import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.places.GeoSearch

/** Two distinct recent outside fixes, not a guessed departure time. No location history is retained. */
internal class AdaptiveDepartureEvidence(
    private val latitude: Double,
    private val longitude: Double,
    private val radiusM: Double,
    private val checkedInAt: Long,
) {
    enum class Decision { NONE, VERIFY, EXIT, INSIDE }
    private var lastSeenAt = checkedInAt
    private var outsideAt: Long? = null
    private var emitted = false

    fun observe(sample: LocationSample, now: Long): Decision {
        val at = sample.capturedAt
        val accuracy = sample.accuracyM ?: return Decision.NONE
        if (at <= lastSeenAt || now - at !in 0L..30_000L || !accuracy.isFinite() || accuracy <= 0 ||
            !GeoSearch.validCoordinates(sample.latitude, sample.longitude)) return Decision.NONE
        lastSeenAt = at
        val distance = GeoSearch.distanceMeters(latitude, longitude, sample.latitude, sample.longitude)
        if (distance + accuracy <= radiusM) {
            outsideAt = null
            emitted = false
            return Decision.INSIDE
        }
        if (emitted) return Decision.NONE
        if (accuracy > 100.0 || distance <= radiusM + accuracy) {
            outsideAt = null
            // Coarse or boundary-straddling fixes alone cannot prompt or close a visit.
            return if (distance > radiusM) Decision.VERIFY else Decision.NONE
        }
        val first = outsideAt
        if (first == null || at - first > 30_000L) {
            outsideAt = at
            return Decision.VERIFY
        }
        if (at - first < 5_000L) return Decision.VERIFY
        emitted = true
        return Decision.EXIT
    }
}
