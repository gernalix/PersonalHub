package com.gernalix.luoghi.capsules.geofence

import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.geofence.AdaptiveDepartureEvidence.Decision.*
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveDepartureEvidenceTest {
    private fun policy() = AdaptiveDepartureEvidence(55.67, 12.56, 75.0, 100_000L)
    private fun fix(at: Long, lat: Double = 55.672, accuracy: Double? = 5.0) = LocationSample(lat, 12.56, accuracy, at)

    @Test fun stationaryInsideNeverRequestsPreciseProbes() {
        val p = policy()
        for (t in 1..10) assertEquals(INSIDE, p.observe(fix(100_000L + t * 15_000, 55.67), 100_000L + t * 15_000))
    }

    @Test fun twoFreshOutsideFixesPromptOnceAndConfidentReentryRearms() {
        val p = policy()
        assertEquals(VERIFY, p.observe(fix(110_000), 110_000))
        assertEquals(VERIFY, p.observe(fix(114_000), 114_000))
        assertEquals(EXIT, p.observe(fix(115_000), 115_000))
        assertEquals(NONE, p.observe(fix(130_000), 130_000))
        assertEquals(INSIDE, p.observe(fix(135_000, 55.67), 135_000))
        assertEquals(VERIFY, p.observe(fix(150_000), 150_000))
        assertEquals(EXIT, p.observe(fix(155_000), 155_000))
    }

    @Test fun impreciseBoundaryDoesNotCountAsConfirmedDeparture() {
        val p = policy()
        assertEquals(VERIFY, p.observe(fix(110_000, 55.6708, 40.0), 110_000))
        assertEquals(VERIFY, p.observe(fix(120_000, 55.6708, 40.0), 120_000))
        assertEquals(VERIFY, p.observe(fix(125_000), 125_000))
        assertEquals(EXIT, p.observe(fix(130_000), 130_000))
    }

    @Test fun staleFutureDuplicateAndPreVisitFixesCannotConfirm() {
        val p = policy()
        assertEquals(NONE, p.observe(fix(99_000), 110_000))
        assertEquals(NONE, p.observe(fix(110_000), 141_000))
        assertEquals(NONE, p.observe(fix(150_000), 149_000))
        assertEquals(VERIFY, p.observe(fix(150_000), 150_000))
        assertEquals(NONE, p.observe(fix(150_000), 155_000))
        assertEquals(VERIFY, p.observe(fix(181_000), 181_000))
        assertEquals(EXIT, p.observe(fix(186_000), 186_000))
    }

    @Test fun invalidAccuracyAndCoordinatesNeverPrompt() {
        val p = policy()
        assertEquals(NONE, p.observe(fix(110_000, accuracy = null), 110_000))
        assertEquals(NONE, p.observe(fix(115_000, accuracy = Double.NaN), 115_000))
        assertEquals(NONE, p.observe(fix(120_000, Double.NaN), 120_000))
        assertEquals(VERIFY, p.observe(fix(125_000, accuracy = 200.0), 125_000))
    }
}
