package com.gernalix.luoghi.capsules.geofence

import com.gernalix.luoghi.capsules.location.LocationSample
import com.gernalix.luoghi.capsules.location.isUsableForCoverage
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.random.Random

/** Synthetic platform and clock. The selection, renewal gate and adaptive evidence are production code. */
class GeofenceTrajectorySimulationTest {
    private enum class Layout { SPARSE, ADJACENT, OVERLAPPING }
    private enum class Travel(val metersPerSecond: Double) { WALK(1.4), CYCLE(5.5), DRIVE(16.0) }
    private data class Point(val x: Double, val y: Double = 0.0) {
        fun fix(at: Long, accuracy: Double?) = LocationSample(y / METERS_PER_DEGREE, x / METERS_PER_DEGREE, accuracy, at)
        fun distance(other: Point) = hypot(x - other.x, y - other.y)
    }

    private data class Delivery(val at: Long, val fix: LocationSample, val macro: Boolean)

    private class Counts {
        var routes = 0
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        var registrationBatches = 0
        var registrations = 0
        var removals = 0
        var peakSlots = 0
        val latencyMs = mutableListOf<Long>()

        fun observe(expected: Long?, delivered: Long?) {
            routes++
            when {
                delivered != null && expected != null && delivered >= expected -> {
                    tp++
                    latencyMs += delivered - expected
                }
                delivered != null -> {
                    fp++
                    if (expected != null) fn++
                }
                expected != null -> fn++
                else -> tn++
            }
        }

        fun report(name: String): String {
            fun rate(n: Int, d: Int) = if (d == 0) "n/a" else String.format(Locale.ROOT, "%.2f%%", n * 100.0 / d)
            val sorted = latencyMs.sorted()
            fun percentile(fraction: Double) = sorted.getOrNull((sorted.size * fraction).roundToInt().coerceAtLeast(1) - 1)
            return "GEOFENCE $name routes=$routes tp=$tp fp=$fp fn=$fn tn=$tn " +
                "precision=${rate(tp, tp + fp)} recall=${rate(tp, tp + fn)} " +
                "latency_ms_p50=${percentile(0.50)} latency_ms_p95=${percentile(0.95)} " +
                "registration_batches=$registrationBatches registered_slots=$registrations removed_slots=$removals peak_slots=$peakSlots"
        }
    }

    @Test fun seededRoutesExerciseEligibilityAndCoverage() {
        val total = Counts()
        for (size in listOf(10, 100, 101, 1_000, 10_000)) {
            val counts = Counts()
            for (layout in Layout.entries) for (travel in Travel.entries) for (seed in 0 until 72) {
                route(size, layout, travel, seed, counts, total)
            }
            println(counts.report("catalog_$size"))
        }
        println(total.report("arrivals"))
        assertEquals(3_240, total.routes)
        assertEquals(100, total.peakSlots)
        assertTrue(total.registrationBatches > total.routes)
        assertTrue(total.tp > 0 && total.tn > 0)
    }

    @Test fun retainedOutsideFencesCannotCrowdOutAConfidentArrival() {
        val destination = candidate(TARGET, Point(225.0), 58f)
        val decoys = (1..100).map { candidate("retained-$it", Point(144.0), 50f, it.toLong()) }
        val catalog = decoys + destination
        val active = decoys.first().id
        val first = GeofenceCoverage.select(catalog, Point(0.0).fix(START, 5.0), emptySet(), active)
        val retained = first.orderedIds.take(first.placeLimit).toSet()
        assertFalse(TARGET in retained)
        val atStop = GeofenceCoverage.select(catalog, Point(225.0).fix(START + 60_000L, 5.0), retained, active)
        assertEquals(active, atStop.orderedIds.first())
        val selected = atStop.orderedIds.take(atStop.placeLimit)
        assertEquals(99, selected.size)
        assertTrue(TARGET in selected)
        assertEquals(98, selected.count { it in retained })
        assertEquals(200f, requireNotNull(atStop.renewalRadiusM), 0f)

        val uncertain = GeofenceCoverage.select(catalog, Point(225.0).fix(START + 60_000L, 75.0), retained, active)
        assertEquals(retained, uncertain.orderedIds.take(uncertain.placeLimit).toSet())
    }

    private fun route(size: Int, layout: Layout, travel: Travel, seed: Int, vararg counts: Counts) {
        val random = Random(21_969 + seed)
        val destination = Point(if (layout == Layout.SPARSE) 1_560.0 else 225.0)
        val targetRadius = 58f
        val stop = if (seed % 8 == 0) Point(destination.x, 70.0) else destination
        val stayMs = if (seed % 4 == 1) 35_000L else 390_000L
        val arrival = START + (destination.x / travel.metersPerSecond * 1_000).toLong()
        val leave = arrival + stayMs
        val catalog = buildList {
            add(candidate(TARGET, destination, targetRadius))
            repeat(size - 1) { i ->
                val crowded = layout != Layout.SPARSE && i < 99
                val near = when {
                    layout == Layout.OVERLAPPING && i < 2 -> Point(245.0 + i * 18, 30.0)
                    crowded -> Point(144.0 + random.nextDouble(-5.0, 5.0), random.nextDouble(-23.0, 23.0))
                    else -> Point(random.nextDouble(-1_500.0, 1_750.0), random.nextDouble(180.0, 3_000.0))
                }
                add(candidate("zone-$i", near, if (crowded) random.nextInt(45, 54).toFloat() else 45f, i.toLong()))
            }
        }
        val retainedActive = if (seed % 7 == 0) catalog.last().id else null
        var anchor: LocationSample? = null
        var radius: Double? = null
        var slots = emptySet<String>()
        var insideSince: Long? = null
        var sentDwell = false
        var delivered: Long? = null
        var groundInsideSince: Long? = null
        var groundDue: Long? = null
        var macroOutside = false
        var queued: Delivery? = null

        fun register(sample: LocationSample, replace: Boolean = false) {
            val earlierRadius = radius
            val earlierAnchor = anchor
            val prior = if (replace) emptySet() else slots
            anchor = sample.takeIf { size > GeofenceCoverage.MAX_GEOFENCES }
            val plan = GeofenceCoverage.select(catalog, anchor, prior, retainedActive)
            val next = plan.orderedIds.take(plan.placeLimit).toSet()
            radius = plan.renewalRadiusM?.toDouble()
            val hasMacro = radius != null
            val changedMacro = hasMacro && (replace || radius != earlierRadius || anchor != earlierAnchor)
            val additions = (next - prior).size + if (changedMacro) 1 else 0
            val removals = (slots - next).size + if (replace) (slots intersect next).size else 0
            val activeSlots = next.size + if (hasMacro) 1 else 0
            assertTrue(activeSlots <= GeofenceCoverage.MAX_GEOFENCES)
            assertTrue(retainedActive == null || retainedActive in next)
            for (bucket in counts) {
                if (additions > 0) bucket.registrationBatches++
                bucket.registrations += additions
                bucket.removals += removals + if (replace && earlierRadius != null) 1 else 0
                bucket.peakSlots = maxOf(bucket.peakSlots, activeSlots)
            }
            if (TARGET !in prior || TARGET !in next) {
                insideSince = null
                sentDwell = false
            }
            slots = next
            macroOutside = false
        }

        register(Point(0.0).fix(START, 5.0))
        for (at in START..(leave + 90_000L) step 5_000L) {
            val progress = ((at - START).toDouble() / (arrival - START)).coerceAtMost(1.0)
            val truth = when {
                at < arrival -> Point(stop.x * progress, stop.y * progress)
                at <= leave -> stop
                else -> Point(stop.x + travel.metersPerSecond * (at - leave) / 1_000, stop.y)
            }
            if (truth.distance(destination) <= targetRadius) {
                val began = groundInsideSince ?: at.also { groundInsideSince = it }
                if (at - began >= DWELL_MS && groundDue == null) groundDue = began + DWELL_MS
            } else groundInsideSince = null

            val blackout = seed % 9 == 0 && at in arrival - 12_000L..arrival + 45_000L
            val noisy = seed % 6 == 0
            val bias = if (seed % 8 == 0 && noisy) -28.0 else 0.0
            val jitter = if (noisy) 13.0 else 2.0
            val measured = Point(truth.x + random.nextDouble(-jitter, jitter), truth.y + bias + random.nextDouble(-jitter, jitter))
            val fixTime = if (seed % 11 == 0 && at > arrival + 5_000 && at < arrival + 20_000) at - 125_000L else at
            val fix = measured.fix(fixTime, if (noisy) 20.0 else 4.0)

            // A simulated boot clears registrations and the native dwell clock.
            if (seed % 13 == 0 && at - arrival in 110_000L until 115_000L)
                register(fix, replace = true)

            val pending = queued
            if (pending != null && at >= pending.at) {
                queued = null
                if (GeofenceCoverage.shouldRecenterForFix(anchor, radius, pending.fix, at, pending.macro)) {
                    val chosen = fix.takeIf { !blackout && it.isUsableForCoverage(at, pending.fix.capturedAt) }
                        ?: pending.fix.takeIf { it.isUsableForCoverage(at) }
                    if (chosen != null) register(chosen)
                }
            }
            if (blackout) continue
            val technicalRadius = radius
            if (technicalRadius != null) {
                val displacement = GeofenceCoverage.distanceBetween(requireNotNull(anchor), fix)
                val outside = displacement > technicalRadius
                val macroExit = outside && !macroOutside && seed % 5 != 0
                macroOutside = outside
                val passive = (at - START) % 60_000L == 0L && seed % 7 != 0
                if (queued == null && (macroExit || passive) &&
                    GeofenceCoverage.shouldRecenterForFix(anchor, technicalRadius, fix, at, macroExit)) {
                    val osDelay = if (macroExit) (seed % 4) * 15_000L else 0L
                    queued = Delivery(at + osDelay + (seed % 3) * 5_000L, fix, macroExit)
                }
            }
            if (TARGET in slots && measured.distance(destination) <= targetRadius) {
                val began = insideSince ?: fixTime.also { insideSince = it }
                if (!sentDwell && fixTime - began >= DWELL_MS) {
                    sentDwell = true
                    if (delivered == null) delivered = at + (seed % 6) * 11_000L + (seed % 3) * 1_000L
                }
            } else {
                insideSince = null
                sentDwell = false
            }
        }
        for (bucket in counts) bucket.observe(groundDue, delivered)
    }

    @Test fun adaptiveDepartureUsesDistinctFreshFixesAcrossTravelModes() {
        val counts = Counts()
        val center = Point(0.0)
        for (travel in Travel.entries) for (seed in 0 until 240) {
            val evidence = AdaptiveDepartureEvidence(0.0, 0.0, 60.0, START - 5_000L)
            val departing = seed % 3 != 0
            val random = Random(seed + 11)
            var expected: Long? = null
            var detected: Long? = null
            for (seconds in 0..150 step 5) {
                val at = START + seconds * 1_000L
                val truth = Point(if (departing) travel.metersPerSecond * seconds else 52.0)
                if (truth.distance(center) > 60 && expected == null) expected = at
                if (seed % 10 == 0 && seconds in 10..110) continue
                val sampledAt = when {
                    seed % 11 == 0 -> at - 45_000L
                    seed % 7 == 0 && seconds % 10 != 0 -> at - 10_000L
                    else -> at
                }
                val noisy = Point(truth.x + random.nextDouble(-12.0, 12.0))
                val accuracy = if (seed % 8 == 0) 110.0 else 15.0
                if (evidence.observe(noisy.fix(sampledAt, accuracy), at) == AdaptiveDepartureEvidence.Decision.EXIT) {
                    assertNull("Only one exit per sustained departure", detected)
                    detected = at
                }
            }
            counts.observe(expected, detected)
        }
        println(counts.report("adaptive_exits"))
        assertEquals(720, counts.routes)
        assertEquals(0, counts.fp)
        assertTrue(counts.tp > 0 && counts.fn > 0)
    }

    private fun candidate(id: String, point: Point, radius: Float, updatedAt: Long = 0L) =
        GeofenceCoverage.Candidate(id, point.y / METERS_PER_DEGREE, point.x / METERS_PER_DEGREE, radius, updatedAt)

    private companion object {
        const val START = 1_000_000L
        const val DWELL_MS = 300_000L
        const val METERS_PER_DEGREE = 111_195.0
        const val TARGET = "destination"
    }
}
