package com.gernalix.luoghi.capsules.places

import com.gernalix.personalhub.core.location.PlaceRadius
import org.json.JSONObject

/** For saved entries without a mapped outline, use only category evidence or a personal label. */
internal object SavedPlaceRadius {
    fun suggested(
        name: String,
        raw: String? = null,
        tags: Set<String> = PlaceAutoTags.fromSaved(name, raw),
    ): Int? {
        val info = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (info != null && info.optString("name").equals(name.trim(), true)) {
            val kind = info.optString("category")
            val type = info.optString("type")
            if (kind.isNotBlank() && type.isNotBlank() && type !in setOf("house", "road", "residential", "yes")) {
                return PlaceRadius.meters(kind, type, info.optInt("extent_m"))
            }
        }
        val type = when {
            "parco giochi" in tags -> "playground"
            "bosco" in tags || "riserva naturale" in tags -> "forest"
            "verde" in tags || "parco" in tags -> "park"
            "parco divertimenti" in tags -> "theme_park"
            "ospedale" in tags -> "hospital"
            "palestra" in tags -> "fitness_centre"
            "museo" in tags -> "museum"
            "biblioteca" in tags -> "library"
            "panificio" in tags || "pasticceria" in tags || "macelleria" in tags || "pescheria" in tags -> "bakery"
            "alimentari" in tags -> "supermarket"
            "negozio" in tags -> "retail"
            "farmacia" in tags -> "pharmacy"
            "caffetteria" in tags -> "cafe"
            "ristorante" in tags -> "restaurant"
            "bar" in tags -> "bar"
            "banca" in tags -> "bank"
            "alloggio" in tags -> "hotel"
            "istruzione" in tags -> "school"
            "trasporti" in tags -> "station"
            tags == setOf("casa") -> return 25
            tags == setOf("lavoro") -> return 40
            else -> return null
        }
        return PlaceRadius.meters("amenity", type)
    }
}
