package com.gernalix.personalhub.core.location

import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import org.xml.sax.Attributes

private val whitespace = Regex("\\s+")
private fun String.clean() = trim().replace(whitespace, " ").take(160)

/** Import a complete public city extract without sending location, search text or saved places. */
class CopenhagenPublicData private constructor(
    private val entries: MutableMap<String, PublicPlace>,
    private val businesses: Map<String, List<String>>,
) {
    val places: Collection<PublicPlace> get() = entries.values

    fun addAddresses(foodXml: InputStream) {
        val fields = setOf("ID_nummer", "Virksomhed", "Adresse", "Postnummer", "By")
        var linked = 0
        var rows = 0
        val xml = object : PublicXml() {
            private val row = HashMap<String, String>()
            private val text = StringBuilder()
            private var field: String? = null
            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                if (qName == "Row") row.clear()
                field = qName.takeIf { it in fields }
                text.clear()
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (field != null) {
                    require(text.length + length <= 4096)
                    text.append(ch, start, length)
                }
            }
            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (qName == field) row[qName] = text.toString().clean()
                field = null
                if (qName != "Row") return
                rows++
                val refs = businesses[row["ID_nummer"]] ?: return
                val name = row["Virksomhed"] ?: return
                val street = row["Adresse"]?.takeIf(String::isNotBlank) ?: return
                val city = row["By"]?.takeIf(String::isNotBlank) ?: return
                val zip = row["Postnummer"]?.takeIf { it.length == 4 && it.all(Char::isDigit) } ?: return
                for (id in refs) {
                    val place = entries.getValue(id)
                    if (place.name.isBlank() || !name.contains(place.name, ignoreCase = true)) continue
                    entries[id] = place.copy(address = "$street, $zip $city")
                    linked++
                }
            }
        }
        xml.parse(foodXml, "Root")
        require(rows >= 30_000 && linked >= 4_000) { "Incomplete food business registry" }
    }

    /** Missing once is a warning. A second, distinct complete snapshot retires only the public copy. */
    fun updated(previous: List<PublicPlace>, edition: Long): List<PublicPlace> {
        val active = previous.filter { it.missingSince == 0L }
        require(edition > 0 && entries.size in 23_000..80_000)
        require(active.count { it.osmId in entries } >= active.size * 0.90) { "Incomplete venue coverage" }
        return buildList {
            addAll(entries.values)
            for (old in previous) {
                if (old.osmId in entries) continue
                if (old.missingSince == 0L) add(old.copy(missingSince = edition))
                else if (old.missingSince >= edition) add(old)
            }
        }
    }

    companion object {
        fun readOsm(compressed: InputStream, scratch: File): CopenhagenPublicData {
            val handler = Extract(scratch)
            GZIPInputStream(compressed, 64 * 1024).use {
                handler.parse(BoundedInputStream(it, 1_900_000_000L), "osm")
            }
            require(handler.nodes.size > 3_000_000 && handler.ways.size > 400_000)
            return CopenhagenPublicData(handler.entries, handler.businesses)
        }
    }
}

private val kinds = listOf("shop", "amenity", "healthcare", "tourism", "leisure", "public_transport",
    "railway", "office", "craft", "historic", "aeroway", "club", "emergency", "natural", "place",
    "highway", "landuse", "building", "man_made")
private val allowed = mapOf(
    "place" to setOf("square", "island", "islet"),
    "public_transport" to setOf("platform", "station", "entrance"),
    "railway" to setOf("station", "halt", "subway_entrance", "tram_stop"),
    "highway" to setOf("bus_stop", "rest_area", "services", "pedestrian"),
    "building" to setOf("public", "civic", "government", "train_station", "museum", "stadium", "sports_hall",
        "school", "kindergarten", "university", "library", "commercial", "retail", "hospital"),
    "natural" to setOf("beach", "wood", "peak", "bay", "cape", "spring", "cave_entrance"),
    "landuse" to setOf("cemetery", "recreation_ground", "retail", "village_green", "forest", "allotments"),
    "man_made" to setOf("pier", "lighthouse", "tower", "observatory", "windmill", "water_tower"),
    "emergency" to setOf("ambulance_station", "lifeguard", "designated_area"),
)
private val unnamed = setOf("playground", "toilets", "drinking_water", "dog_park", "picnic_site", "swimming_pool",
    "bathing_place", "beach", "viewpoint", "skate_park", "sports_centre", "public_bath")
private val attributes = setOf("name:en", "name:da", "alt_name", "short_name", "description", "opening_hours",
    "brand", "operator", "network", "phone", "contact:phone", "website", "contact:website", "internet_access",
    "wheelchair", "wheelchair:description", "toilets:wheelchair", "toilets", "outdoor_seating", "fee", "access",
    "sport", "cuisine", "diet:vegan", "diet:vegetarian", "takeaway", "delivery", "indoor", "level", "capacity",
    "wikidata", "wikipedia", "architect", "start_date", "changing_table", "reservation", "opening_date",
    "entrance", "bicycle_parking", "supervised")
private val inactive = setOf("disused", "abandoned", "demolished", "proposed")
private val restricted = setOf("private", "no", "permit", "military")
private val excluded = setOf("no", "vacant", "closed", "construction", "bench", "waste_basket", "waste_disposal",
    "parking_space", "bicycle_parking", "parking_entrance")
private val fields = attributes + inactive + kinds + setOf("name", "fvst:navnelbnr", "branch", "type",
    "addr:housenumber", "addr:street", "addr:postcode", "addr:city", "addr:full")

private class Extract(scratch: File) : PublicXml() {
    val entries = LinkedHashMap<String, PublicPlace>()
    val businesses = HashMap<String, MutableList<String>>()
    val nodes = OsmCoordinateIndex(scratch, 7_000_000)
    val ways = OsmCoordinateIndex(scratch, 1_200_000)
    private val tags = HashMap<String, String>()
    private val way = OsmWayReferences(scratch, 10_000_000)
    private val area = OsmArea()
    private val rings = ArrayList<Long>()
    private var id = 0L
    private var position = 0L
    private var lastRelationId = 0L

    override fun startElement(uri: String?, localName: String?, qName: String, a: Attributes) {
        when (qName) {
            "node", "way", "relation" -> {
                tags.clear()
                id = a.getValue("id").toLong()
                position = 0L
                if (qName == "node") {
                    position = OsmCoordinateIndex.point(a.getValue("lat").toDouble(), a.getValue("lon").toDouble())
                    nodes.put(id, position)
                } else if (qName == "way") way.begin()
                else {
                    require(id > lastRelationId)
                    lastRelationId = id
                    rings.clear()
                }
            }
            "nd" -> way.add(a.getValue("ref").toLong())
            "member" -> if (a.getValue("type") == "way" && a.getValue("role") != "label") {
                val role = a.getValue("role").orEmpty()
                if (role.isEmpty() || role == "outer" || role == "inner") {
                    require(rings.size < 65_536)
                    rings.add(ways[a.getValue("ref").toLong()])
                }
            }
            "tag" -> {
                val key = a.getValue("k")
                if (key in fields) tags[key] = a.getValue("v")
            }
        }
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        when (qName) {
            "node" -> if (tags.isEmpty()) return
            "way" -> {
                ways.put(id, way.range())
                if (!way.closed() || tags.isEmpty()) return
            }
            "relation" -> if (tags["type"] != "multipolygon") return
            else -> return
        }
        if (tags["access"] in restricted || inactive.any { tags[it] == "yes" }) return
        val category = kinds.firstOrNull { tags.containsKey(it) } ?: return
        val type = tags.getValue(category).clean()
        if (type.isBlank() || type in excluded || allowed[category]?.contains(type) == false) return
        val name = tags["name"].orEmpty().clean().ifEmpty { tags["brand"].orEmpty().clean() }
        if (name.isEmpty() && type !in unnamed) return
        if (qName != "node") {
            area.clear()
            if (qName == "way") way.append(way.range(), area, nodes)
            else for (ring in rings) way.append(ring, area, nodes)
            position = area.point()
        }
        if (position == 0L) return
        val lat = OsmCoordinateIndex.latitude(position)
        val lon = OsmCoordinateIndex.longitude(position)
        if (lat <= 55.55 || lat >= 55.95 || lon <= 12.15 || lon >= 12.77) return
        val key = qName.first().toString() + id
        val extra = JSONObject()
        tags.keys.filter { it in attributes }.sorted().forEach { extra.put(it, tags.getValue(it).clean()) }
        val street = tags["addr:street"].orEmpty()
        val number = tags["addr:housenumber"].orEmpty()
        val district = listOfNotNull(tags["addr:postcode"], tags["addr:city"]).joinToString(" ")
        val address = if (street.isNotBlank() && number.isNotBlank()) {
            if (district.isBlank()) "$street $number" else "$street $number, $district"
        } else tags["addr:full"].orEmpty()
        require(entries.size < 80_000)
        val (extent, outline) = if (qName == "node") (0 to "") else area.dimensions(position)
        entries[key] = PublicPlace(key, name, category, type, tags["branch"].orEmpty().clean(),
            address.clean(), lat, lon, extra.toString(), extentM = extent, outline = outline)
        tags["fvst:navnelbnr"]?.let { businesses.getOrPut(it) { mutableListOf() }.add(key) }
    }
}
