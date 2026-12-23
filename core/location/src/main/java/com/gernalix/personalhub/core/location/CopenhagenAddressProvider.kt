package com.gernalix.personalhub.core.location

import android.content.Context
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Public DAR entrances, grouped by street and postal district. See core/location/ADDRESSES.md. */
class CopenhagenAddressProvider(context: Context) : LocationSuggestionProvider {
    override val source = LocationSuggestionSource.Copenhagen
    override val isConfigured = true
    private val app = context.applicationContext

    // Parse only the street index up front. House numbers and coordinates stay packed until matched.
    private val streets by lazy {
        try {
            app.assets.open("addresses/copenhagen.tsv.gzip").use { asset ->
                GZIPInputStream(asset).bufferedReader().useLines { lines ->
                    lines.map { line ->
                        val row = line.split('\t', limit = 3)
                        require(row.size == 3 && row.all(String::isNotBlank))
                        Street(row[0], row[1], row[2])
                    }.toList()
                }
            }
        } catch (_: IOException) {
            emptyList() // A missing asset must not prevent a platform lookup.
        }
    }

    override suspend fun search(query: String): List<LocationSuggestion> = withContext(Dispatchers.IO) {
        val input = searchKey(query.substringBefore(','))
        if (input.length < 3) return@withContext emptyList()
        val district = searchKey(query.substringAfter(',', "").substringBefore(','))
        val number = input.substringAfterLast(' ', "").takeIf { it.firstOrNull()?.isDigit() == true }
        val road = if (number == null) input else input.substringBeforeLast(' ')
        val candidates = streets.asSequence().filter { street ->
            (street.key == road || (number == null && street.key.startsWith(road))) &&
                (district.isEmpty() || searchKey(street.district).contains(district))
        }
        // Show different streets for a prefix. Once a street is complete, offer its real entrances.
        val exact = candidates.filter { it.key == road }.toList()
        if (exact.isEmpty()) {
            candidates.distinctBy { it.key }.take(LIMIT).map { street ->
                street.suggestion(street.entries.substringBefore(' '))
            }.toList()
        } else {
            val matches = exact.asSequence().flatMap { street ->
                street.entries.splitToSequence(' ').filter { entry ->
                    number == null || entry.startsWith(number, ignoreCase = true)
                }.map { entry -> street to entry }
            }
            // An exact number in another district comes before a longer number with the same prefix.
            val ranked = if (number == null) matches else matches.sortedBy { (_, entry) ->
                !entry.substringBefore(',').equals(number, ignoreCase = true)
            }
            ranked.take(LIMIT).map { (street, entry) -> street.suggestion(entry) }.toList()
        }
    }

    override suspend fun resolve(suggestion: LocationSuggestion) = suggestion.resolveCoordinates(source)

    private class Street(val name: String, val district: String, val entries: String) {
        val key = searchKey(name)
        fun suggestion(entry: String): LocationSuggestion {
            val (number, latitude, longitude) = entry.split(',')
            val primary = "$name $number"
            return LocationSuggestion(
                id = "dar:$district:$primary",
                primaryText = primary,
                secondaryText = district,
                source = LocationSuggestionSource.Copenhagen,
                resolvedAddress = "$primary, $district, Denmark",
                latitude = latitude.toDouble(),
                longitude = longitude.toDouble(),
            )
        }
    }

    private companion object {
        const val LIMIT = 6
        private val separators = Regex("[^\\p{L}\\p{N}]+")
        private fun searchKey(value: String): String = value.lowercase().replace(separators, " ").trim()
            .replace('ø', 'o').replace('å', 'a').replace("æ", "ae")
    }
}
