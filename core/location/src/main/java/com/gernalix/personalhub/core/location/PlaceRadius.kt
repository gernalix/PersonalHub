package com.gernalix.personalhub.core.location

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/** Radius in metres. A known footprint wins within sensible bounds for that destination.
 * Maps without outlines use a type estimate. GPS accuracy is applied separately at detection. */
object PlaceRadius {
    fun meters(category: String, type: String, extent: Int = 0): Int {
        val typical = when (type) {
            "park", "recreation_ground", "garden", "dog_park", "cemetery" -> 180
            "forest", "nature_reserve", "wood" -> 350
            "theme_park", "zoo", "golf_course", "beach", "university" -> 200
            "airport", "aerodrome" -> 450
            "stadium", "hospital", "mall", "shopping_centre", "sports_centre" -> 110
            "school", "college", "station", "bus_station", "ferry_terminal", "department_store" -> 70
            "museum", "sports_hall", "pitch", "square", "hotel", "cinema", "theatre", "swimming_pool" -> 50
            "supermarket", "fitness_centre", "library", "playground", "kindergarten", "fuel" -> 35
            "restaurant", "bar", "pub", "clinic", "place_of_worship", "bank", "gallery" -> 25
            "atm", "drinking_water", "toilets", "kiosk", "vending_machine", "platform" -> 15
            else -> when (category) {
                "shop", "craft", "amenity", "healthcare" -> 20
                "leisure", "historic", "tourism", "building", "office" -> 40
                "natural", "landuse", "place" -> 140
                "public_transport", "railway", "highway" -> 25
                else -> 35
            }
        }
        if (extent <= 0) return typical
        val maximum = when {
            typical >= 140 -> 2_500
            typical >= 70 -> 600
            typical >= 35 -> 180
            else -> 80
        }
        return (extent.coerceAtMost(maximum) + 4).coerceIn(15, maximum)
    }

    internal const val NORTH = 111_195.0
    internal fun east(latitude: Double) = NORTH * cos(Math.toRadians(latitude))
}

/** Signed distance from a fix to the nearest mapped edge. Negative inside, positive outside.
 * Coordinates are metre offsets from the venue point. Slashes separate disconnected lines. */
fun PublicPlace.boundaryDistanceM(lat: Double, lon: Double): Double? {
    if (outline.isEmpty()) return null
    val x = (lon - longitude) * PlaceRadius.east(latitude)
    val y = (lat - latitude) * PlaceRadius.NORTH
    var inside = false
    var nearest = Double.POSITIVE_INFINITY
    for (line in outline.splitToSequence('/')) {
        var first = true
        var a = 0.0
        var b = 0.0
        for (vertex in line.splitToSequence(';')) {
            val c = vertex.substringBefore(',').toDouble()
            val d = vertex.substringAfter(',').toDouble()
            if (!first) {
                val dx = c - a
                val dy = d - b
                if ((b > y) != (d > y) && x < a + dx * (y - b) / dy) inside = !inside
                val length2 = dx * dx + dy * dy
                if (length2 > 0.0) {
                    val t = (((x - a) * dx + (y - b) * dy) / length2).coerceIn(0.0, 1.0)
                    nearest = min(nearest, hypot(x - a - t * dx, y - b - t * dy))
                }
            }
            a = c
            b = d
            first = false
        }
    }
    return if (!nearest.isFinite()) null else if (inside) -nearest else nearest
}
