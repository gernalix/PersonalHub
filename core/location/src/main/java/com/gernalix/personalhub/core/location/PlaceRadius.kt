package com.gernalix.personalhub.core.location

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
}
