package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import androidx.compose.material3.LocalTextStyle
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldRole
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.json.JSONObject
import java.util.Locale

/** Explicit components win over the conservative, comma-delimited address fallback. */
data class HubAddress(
    val road: String?, val number: String?, val neighbourhood: String?, val city: String?,
    val country: String?, val countryCode: String? = null,
) {
    override fun toString() = "HubAddress"

    fun values(slot: String, includeBuilding: Boolean): List<HubValue> = buildList {
        val nation = countryCode?.let(::hubValueName) ?: country?.let(::hubValueName).orEmpty()
        val locality = city?.let { nation + "\u001f" + hubValueName(it) }
        fun component(kind: String, text: String, scope: String = "", id: String = hubValueName(text)) {
            add(HubValue("$slot.$kind", text, HubValueKey.Field("address.$kind", scope, id)))
        }
        if (locality != null && road != null) {
            component("road", road, locality)
            if (includeBuilding && number != null) component("building", "$road $number, $city", locality, hubValueName("$road $number"))
        }
        if (locality != null && neighbourhood != null) component("neighbourhood", neighbourhood, locality)
        if (city != null) component("city", city, nation)
        if (country != null) component("country", country, id = nation)
    }

    companion object {
        private val street = Regex("""^(.+?\p{L}\.?)\s+(\d{1,5}\s?\p{L}?(?:[-/]\d+\p{L}?)?)$""")
        private val streetFirstNumber = Regex("""^(\d{1,5}\p{L}?)\s+(\p{L}.+)$""")
        private val postalCity = Regex("""^(?:[A-Z]{1,3}-)?\d{3,6}\s+([\p{L} .’'()-]+)$""")
        private val town = Regex("""^[\p{L}][\p{L} .’'()-]{1,64}$""")
        private val numbered = Regex("""^\d{1,5}\p{L}?(?:[-/]\d+\p{L}?)?$""")
        private val countries by lazy {
            buildMap {
                for (id in Locale.getISOCountries()) {
                    val locale = Locale.Builder().setRegion(id).build()
                    put(hubValueName(id), id)
                    for (language in listOf(Locale.ENGLISH, Locale.ITALIAN, Locale.forLanguageTag("da"), Locale.getDefault())) {
                        put(hubValueName(locale.getDisplayCountry(language)), id)
                    }
                }
            }
        }

        fun parse(text: String, geo: JSONObject? = null): HubAddress {
            val parts = text.split(',', '\n').map(String::trim).filter(String::isNotEmpty).toMutableList()
            val first = parts.firstOrNull().orEmpty()
            val after = street.matchEntire(first)
            val before = streetFirstNumber.matchEntire(first)
            val separate = parts.size >= 3 && numbered.matches(parts[1])
            val line = after?.groupValues?.get(1) ?: before?.groupValues?.get(2) ?: first.takeIf { separate }
            val house = after?.groupValues?.get(2) ?: before?.groupValues?.get(1) ?: parts.getOrNull(1)?.takeIf { separate }
            val countryName = parts.lastOrNull()?.takeIf { parts.size > 1 && hubValueName(it) in countries }
            if (countryName != null) parts.removeAt(parts.lastIndex)
            val rest = parts.drop(if (separate) 2 else 1)
            val townName = rest.mapNotNull { postalCity.matchEntire(it)?.groupValues?.get(1)?.trim() }.singleOrNull()
                ?: rest.singleOrNull()?.takeIf { line != null && town.matches(it) }
            fun part(vararg keys: String) = keys.firstNotNullOfOrNull { key -> (geo?.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty) }
            val road = part("road", "pedestrian", "residential", "footway")
            val compatible = road == null || line == null || hubValueName(road) == hubValueName(line)
            val country = countryName ?: part("country")
            return HubAddress(
                line ?: road, house ?: part("house_number").takeIf { compatible },
                part("neighbourhood", "quarter", "suburb").takeIf { compatible },
                townName ?: part("city", "town", "village", "municipality").takeIf { compatible },
                country, country?.let { countries[hubValueName(it)] } ?: part("country_code"),
            )
        }
    }
}

data class HubPlaceAddress(val ref: HubEntityRef, val name: String, val address: String, val parts: HubAddress, val metadata: JSONObject?) {
    override fun toString() = "HubPlaceAddress"
}

/** Saved local data only. Coordinates that have since been edited invalidate cached reverse geocoding. */
fun hubPlaceAddresses(context: Context): Map<String, HubPlaceAddress> =
    PersonalHubDatabase.get(context).openHelper.readableDatabase.query("""
        SELECT p.uuid,p.nickname,p.address,m.raw_json FROM places p
        LEFT JOIN place_geo_metadata m ON m.place_uuid=p.uuid AND m.status='FOUND'
            AND p.lat=m.latitude_snapshot AND p.lon=m.longitude_snapshot
    """.trimIndent()).use { c ->
        buildMap {
            while (c.moveToNext()) {
                val id = c.getString(0)
                val data = c.getString(3)?.let { runCatching { JSONObject(it) }.getOrNull() }
                val geo = data?.optJSONObject("address")
                val address = c.getString(2).orEmpty().ifBlank { geo?.optString("formatted").orEmpty() }
                put(id, HubPlaceAddress(HubEntityRef("places", "place", id), c.getString(1).orEmpty(),
                    address, HubAddress.parse(address, geo), data))
            }
        }
    }

/** Tapping the street and the house number answers two different questions. */
@Composable
fun HubAddressText(
    original: String, fields: List<HubValue>, slot: String, modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified, maxLines: Int = Int.MAX_VALUE,
) {
    val scope = LocalHubValues.current
    fun part(kind: String) = fields.firstOrNull { it.field == "$slot.$kind" }
    val road = part("road")
    val building = part("building")
    val city = part("city")
    val country = part("country")
    if (road == null || city == null) {
        HubLinkedText(original, scope.action(part("place")), modifier, style, color, maxLines)
        return
    }
    val number = building?.label?.removePrefix(road.label)?.substringBefore(',')?.trim()
        ?: HubAddress.parse(original).number
    val streetTap = scope.action(road)
    val numberTap = scope.action(building)
    if (streetTap == null && numberTap == null && scope.action(city) == null && scope.action(country) == null) {
        HubLinkedText(original, null, modifier, style, color, maxLines)
        return
    }
    HubFieldFlow(modifier) {
        // House numbers are meaningful on the same street only. Keep both in one cell.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.weight(1f, fill = false)) {
                HubRoleLink(HubFieldRole.Street, road.label, streetTap, style, color, maxLines = 1)
            }
            if (number != null) HubLinkedText(number, numberTap, style = style, color = color, maxLines = 1)
        }
        HubDescribedValue(city, style, maxLines = 1, color = color)
        if (country != null && maxLines > 1) HubDescribedValue(country, style, maxLines = 1, color = color)
    }
}
