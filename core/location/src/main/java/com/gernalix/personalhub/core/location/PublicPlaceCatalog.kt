package com.gernalix.personalhub.core.location

import android.content.Context
import java.io.IOException
import org.json.JSONObject
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Snapshot of public POIs. Independent of the user's Places database and active profile. */
data class PublicPlace(
    val osmId: String,
    val name: String,
    val category: String,
    val type: String,
    val branch: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val attributes: String = "{}",
    val missingSince: Long = 0,
    val extentM: Int = 0,
    val outline: String = "",
) {
    val radiusM = PlaceRadius.meters(category, type, extentM)
    val id get() = "osm:$osmId"
    val title get() = name.ifBlank { type.replace('_', ' ').replaceFirstChar { it.uppercase() } }
    val details get() = address.ifBlank { branch }.ifBlank { "$latitude, $longitude" }
    val displayName get() = if (branch.isNotBlank() && !title.contains(branch, ignoreCase = true))
        "$title · $branch" else title
    val brand by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (attributes.contains("\"brand\"")) JSONObject(attributes).optString("brand").trim() else ""
    }
    fun encode(): String = listOf(osmId, name, category, type, branch, address,
        latitude, longitude, attributes, missingSince, extentM, outline).joinToString("\t")

    internal val key = searchKey(title)
    internal val terms = searchKey("$title $branch $address $type $category")
    private val tagWords by lazy(LazyThreadSafetyMode.PUBLICATION) { searchKey(brand) }
    fun matches(terms: List<String>, normalizedTagText: () -> String): Boolean {
        var extra: String? = null
        for (word in terms) {
            if (word in this.terms || word in tagWords) continue
            if (extra == null) extra = normalizedTagText()
            if (word !in extra) return false
        }
        return true
    }
    // Exclude transport fixtures, artworks and area names from automatic arrivals.
    val isVenue: Boolean get() = missingSince == 0L && name.isNotBlank() && when (category) {
        "shop" -> true
        "amenity" -> type in venues
        "leisure" -> type in recreation
        "healthcare" -> true
        "club" -> true
        "tourism" -> type == "museum" || type == "hotel" || type == "gallery" || type == "theme_park" || type == "zoo"
        else -> false
    }

    internal fun suggestion() = LocationSuggestion(
        id, title, details, LocationSuggestionSource.PublicPlace,
        address.ifBlank { "$title, $details" }, latitude, longitude, suggestedRadiusM = radiusM,
    )

    companion object {
        fun decode(line: String): PublicPlace {
            val row = line.split('\t')
            require(row.size in 9..12 && row[0].isNotEmpty() && row[3].isNotEmpty())
            val lat = row[6].toDouble()
            val lon = row[7].toDouble()
            require(lat in 55.50..56.00 && lon in 12.1..12.85)
            require(row[0].matches(idFormat) && row[8].startsWith('{') && row[8].endsWith('}'))
            return PublicPlace(row[0], row[1], row[2], row[3], row[4], row[5], lat, lon,
                row[8], row.getOrNull(9)?.toLong() ?: 0L, row.getOrNull(10)?.toInt() ?: 0, row.getOrNull(11).orEmpty())
        }

        private val idFormat = Regex("[nwr][0-9]+")
        private val recreation = setOf("fitness_centre", "sports_centre", "swimming_pool", "sports_hall", "stadium", "bowling_alley", "dance",
            "park", "dog_park", "playground", "garden")
        private val venues = setOf("cafe", "restaurant", "fast_food", "food_court", "ice_cream", "pub", "bar",
            "cinema", "library", "theatre", "bank", "townhall", "post_office", "arts_centre", "fuel",
            "pharmacy", "hospital", "clinic", "doctors", "dentist", "veterinary", "school", "kindergarten",
            "university", "college", "community_centre", "events_venue", "place_of_worship", "biergarten")
    }
}

private val separators = Regex("[^\\p{L}\\p{N}]+")
internal fun searchKey(value: String): String = value.lowercase().replace(separators, " ").trim()
    .replace('ø', 'o').replace('å', 'a').replace("æ", "ae")

/** One immutable in-memory index for both address search and geofence coverage. */
class PublicPlaceCatalog private constructor(val places: List<PublicPlace>, val updatedAt: Long) {
    private val byId by lazy { places.associateBy { it.id } }
    fun find(id: String): PublicPlace? = byId[id]

    fun matches(query: String): Sequence<PublicPlace> {
        val terms = words(query)
        return places.asSequence().filter { place -> terms.all { it in place.terms } }
    }

    private val cells = places.groupBy { cell(it.latitude, it.longitude) }

    // Grid prefilter only. The geofence policy applies an exact distance and the fix's accuracy.
    fun nearby(lat: Double, lon: Double, meters: Double, venuesOnly: Boolean = true): List<PublicPlace> {
        if (lat !in 55.50..56.00 || lon !in 12.1..12.85 || meters !in 0.0..3000.0) return emptyList()
        val dy = meters / 110_000
        val dx = meters / 61_000
        return buildList {
            for (y in ((lat - dy) * 100).toInt()..((lat + dy) * 100).toInt()) {
                for (x in ((lon - dx) * 100).toInt()..((lon + dx) * 100).toInt()) {
                    for (place in cells[y * 10_000 + x].orEmpty()) {
                        if (venuesOnly && !place.isVenue) continue
                        if (abs(place.latitude - lat) <= dy && abs(place.longitude - lon) <= dx) add(place)
                    }
                }
            }
        }
    }

    internal fun search(input: String, limit: Int): List<LocationSuggestion> {
        val terms = input.split(' ')
        val first = terms.first()
        val candidates = places.asSequence().filter { place ->
            place.missingSince == 0L && (place.key.startsWith(first) || place.key.contains(" $first")) &&
                terms.all { it in place.terms }
        }
        return candidates.sortedWith(compareBy<PublicPlace> { it.key != input }
            .thenBy { !it.key.startsWith(input) }
            .thenBy { it.address.isBlank() }
            .thenBy { distanceToCentre(it) }
            .thenBy { it.osmId }).take(limit).map { it.suggestion() }.toList()
    }

    private fun distanceToCentre(place: PublicPlace): Double {
        val north = place.latitude - 55.6761
        val east = (place.longitude - 12.5683) * 0.56
        return north * north + east * east
    }

    companion object {
        fun words(query: String) = searchKey(query).split(' ').filter(String::isNotEmpty)
        private fun cell(lat: Double, lon: Double) = (lat * 100).toInt() * 10_000 + (lon * 100).toInt()
        @Volatile private var cached: PublicPlaceCatalog? = null

        suspend fun get(context: Context): PublicPlaceCatalog = withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val stamp = PlaceCatalogFile.PLACES.updatedAt(app)
            synchronized(this@Companion) {
                cached?.takeIf { it.updatedAt == stamp } ?: load(app, stamp).also { cached = it }
            }
        }

        private fun load(context: Context, stamp: Long): PublicPlaceCatalog {
            val entries = try {
                PlaceCatalogFile.PLACES.read(context) { stream ->
                    stream.bufferedReader().useLines { lines -> lines.map(PublicPlace::decode).toList() }
                }
            } catch (_: IOException) {
                emptyList()
            }
            return PublicPlaceCatalog(entries, stamp)
        }
    }
}

class PublicPlaceProvider(context: Context) : LocationSuggestionProvider {
    private val appContext = context.applicationContext
    override val source = LocationSuggestionSource.PublicPlace
    override val isConfigured = true

    override suspend fun search(query: String): List<LocationSuggestion> = withContext(Dispatchers.Default) {
        val input = searchKey(query)
        if (input.length < 3) emptyList() else PublicPlaceCatalog.get(appContext).search(input, 6)
    }

    override suspend fun resolve(suggestion: LocationSuggestion) = suggestion.resolveCoordinates(source)
}
