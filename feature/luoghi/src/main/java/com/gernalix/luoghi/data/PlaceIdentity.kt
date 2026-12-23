package com.gernalix.luoghi.data

import java.text.Normalizer
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot

/** Strong evidence only: proximity alone and shared addresses do not identify a business. */
internal object PlaceIdentity {
    private val genericSuffixes = setOf("supermarket", "supermarked")
    fun normalize(value: String?): String = Normalizer.normalize(value.orEmpty(), Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun businessName(name: String): String {
        val words = name.split(' ')
        return if (words.size > 1 && words.last() in genericSuffixes)
            words.dropLast(1).joinToString(" ") else name
    }

    fun distanceMeters(lat: Double?, lon: Double?, place: PlaceEntity): Double? {
        val a = lat ?: return null
        val b = lon ?: return null
        val c = place.lat ?: return null
        val d = place.lon ?: return null
        if (a !in -90.0..90.0 || c !in -90.0..90.0 ||
            b !in -180.0..180.0 || d !in -180.0..180.0) return null
        return 6_371_000.0 * hypot(
            Math.toRadians(c - a),
            Math.toRadians(((d - b + 540.0) % 360.0) - 180.0) *
                cos(Math.toRadians((a + c) / 2)),
        )
    }

    fun matches(name: String?, address: String?, lat: Double?, lon: Double?,
                place: PlaceEntity, aliases: Collection<String>): Boolean {
        val key = normalize(name)
        if (key.isBlank() || (key == "luogo google maps" || key == "google maps place") || place.archived) return false
        val distance = distanceMeters(lat, lon, place) ?: return false
        val addressKey = normalize(address)
        val existingAddress = normalize(place.address)
        val sameAddress = addressKey.isNotEmpty() && addressKey == existingAddress
        val names = (listOf(place.nickname) + aliases).map(::normalize)
        // Do not override conflicting street addresses just because the GPS points are close.
        if (addressKey.isNotEmpty() && existingAddress.isNotEmpty() && !sameAddress) return false
        val limit = if (sameAddress) 60.0 else 40.0
        if (key in names && distance <= limit) return true
        return sameAddress && distance <= 25.0 && names.any {
            it.isNotBlank() && (businessName(it) == businessName(key) ||
                localityVariant(it, key, address))
        }
    }

    /** A city suffix is evidence only when it also appears as a locality in the shared address. */
    private fun localityVariant(a: String, b: String, address: String?): Boolean {
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        if (!long.startsWith("$short ")) return false
        val suffix = long.removePrefix("$short ")
        if (suffix.isBlank()) return false
        return address.orEmpty().split(',').drop(1).any { component ->
            normalize(component).replace(Regex("^\\d+ "), "") == suffix
        }
    }

    data class Pairing(val target: PlaceEntity, val source: PlaceEntity, val distance: Double, val strong: Boolean)

    /** Only isolated strong pairs are eligible for batch merge; never merge a chain of guesses. */
    fun pairs(places: Collection<PlaceEntity>, aliases: Collection<PlaceAliasEntity> = emptyList()): List<Pairing> {
        val active = places.filterNot { it.archived }
        val aliasNames = aliases.filter { it.appScope == null || it.appScope == "Google Timeline" }
            .groupBy({ it.placeUuid }, { it.alias })
        val pairs = mutableListOf<Pairing>()
        val preference = compareBy<PlaceEntity> { it.sourceApp == "Google Timeline" }
            .thenBy { it.createdAt }.thenBy { it.nickname.length }.thenBy { it.uuid }
        for (i in active.indices) for (j in i + 1 until active.size) {
            val a = active[i]
            val b = active[j]
            val distance = distanceMeters(a.lat, a.lon, b) ?: continue
            if (distance > 120.0) continue
            val aName = normalize(a.nickname)
            val bName = normalize(b.nickname)
            val sameAddress = normalize(a.address).let { it.isNotBlank() && it == normalize(b.address) }
            val strongMatch = matches(a.nickname, a.address, a.lat, a.lon, b, aliasNames[b.uuid].orEmpty()) ||
                matches(b.nickname, b.address, b.lat, b.lon, a, aliasNames[a.uuid].orEmpty())
            val strong = strongMatch && (a.sourceApp == "Google Timeline" || b.sourceApp == "Google Timeline")
            val tokensA = aName.split(' ').filter { it.length >= 3 }.toSet()
            val tokensB = bName.split(' ').filter { it.length >= 3 }.toSet()
            if (!strong && !sameAddress && aName != bName && tokensA.intersect(tokensB).isEmpty()) continue
            val ordered = listOf(a, b).sortedWith(preference)
            pairs.add(Pairing(ordered[0], ordered[1], distance, strong))
        }
        return pairs.sortedWith(compareByDescending<Pairing> { it.strong }.thenBy { it.distance }
            .thenBy { it.target.uuid }.thenBy { it.source.uuid })
    }

    fun safePairs(pairs: List<Pairing>): List<Pairing> {
        val strong = pairs.filter { it.strong }
        val counts = strong.flatMap { listOf(it.target.uuid, it.source.uuid) }.groupingBy { it }.eachCount()
        return strong.filter { counts[it.target.uuid] == 1 && counts[it.source.uuid] == 1 }
    }

    fun candidates(name: String?, address: String?, lat: Double?, lon: Double?,
                   places: Collection<PlaceEntity>, aliases: Collection<PlaceAliasEntity> = emptyList()): List<PlaceEntity> {
        val byPlace = aliases.filter { it.appScope == null || it.appScope == "Google Timeline" }
            .groupBy({ it.placeUuid }, { it.alias })
        return places.filter { matches(name, address, lat, lon, it, byPlace[it.uuid].orEmpty()) }
    }
}
