package com.gernalix.luoghi.capsules.places

import com.gernalix.personalhub.core.location.PublicPlace
import java.text.Normalizer
import org.json.JSONObject

/** User tags are data. Use the same Italian vocabulary for public results and saved Places. */
object PlaceAutoTags {
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private fun key(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase().replace(punctuation, " ").trim()
    private val byType = buildMap {
        fun group(keys: String, vararg tags: String) {
            keys.split(' ').forEach { put(it, tags.toList()) }
        }
        group("supermarket convenience greengrocer grocery deli food frozen_food minimarket", "alimentari", "negozio")
        group("bakery", "panificio", "alimentari", "negozio")
        group("pastry confectionery chocolate", "alimentari", "pasticceria", "negozio")
        group("alcohol wine beverages drinks", "bevande", "negozio")
        group("kiosk newsagent", "edicola", "negozio")
        group("chemist", "cura personale", "negozio")
        group("florist", "fiori", "negozio")
        group("jewelry watches", "gioielleria", "negozio")
        group("furniture houseware doityourself hardware", "casa", "negozio")
        group("sports outdoor", "sport", "negozio")
        group("laundry dry_cleaning", "lavanderia")
        group("optician", "ottica", "salute")
        group("butcher", "macelleria", "alimentari", "negozio")
        group("seafood", "pescheria", "alimentari", "negozio")
        group("mall department_store shopping_centre", "shopping", "centro commerciale")
        group("clothes shoes fashion tailor", "abbigliamento", "negozio")
        group("pet pet_grooming", "animali", "negozio")
        group("toys baby_goods", "bambini", "negozio")
        group("variety_store discount", "discount", "negozio")
        group("tea coffee", "bevande", "negozio")
        group("games video_games", "giochi", "negozio")
        group("music musical_instrument", "musica", "negozio")
        group("second_hand charity antiques", "usato", "negozio")
        group("car car_repair car_parts car_wash", "auto", "trasporti")
        group("books", "libreria", "negozio")
        group("electronics computer mobile_phone", "elettronica", "negozio")
        group("hairdresser beauty cosmetics", "cura personale", "negozio")
        group("restaurant fast_food food_court", "ristorante", "ristorazione")
        group("cafe coffee_shop", "caffetteria", "ristorazione")
        group("bar pub biergarten", "bar", "locali")
        group("ice_cream", "gelateria", "ristorazione")
        group("pharmacy", "farmacia", "salute")
        group("hospital", "ospedale", "salute")
        group("clinic doctors dentist healthcare physiotherapist", "salute")
        group("social_facility nursing_home", "assistenza")
        group("veterinary", "veterinario", "animali")
        group("fitness_centre gym", "palestra", "sport")
        group("stadium sports_centre swimming_pool pitch sports_hall", "sport")
        group("park dog_park recreation_ground", "parco", "verde", "all’aperto")
        group("garden", "giardino", "verde", "all’aperto")
        group("forest wood", "bosco", "verde", "all’aperto")
        group("nature_reserve", "riserva naturale", "verde", "all’aperto")
        group("playground", "parco giochi", "all’aperto")
        group("beach bathing_place", "balneazione", "all’aperto")
        group("concert_hall events_venue", "spettacoli", "cultura")
        group("museum", "museo", "cultura")
        group("library", "biblioteca", "cultura")
        group("artwork gallery arts_centre community_centre memorial", "cultura")
        group("toilets public_bath", "servizi igienici")
        group("drinking_water", "acqua potabile")
        group("square", "piazza", "all’aperto")
        group("picnic_site viewpoint", "all’aperto")
        group("company logistics", "azienda")
        group("government", "servizi pubblici")
        group("school university college kindergarten", "istruzione")
        group("hotel hostel motel guest_house apartment", "alloggio", "viaggi")
        group("station bus_stop bus_station platform subway_entrance tram_stop halt", "trasporti")
        group("parking fuel car_rental charging_station", "auto", "trasporti")
        group("bicycle bicycle_rental", "bicicletta")
        group("bank atm", "banca")
        group("post_office", "posta")
        group("townhall police courthouse", "servizi pubblici")
        group("place_of_worship", "culto")
        group("theme_park amusement_park water_park", "parco divertimenti", "tempo libero")
        group("zoo aquarium", "animali", "tempo libero")
        group("nightclub dance", "musica", "locali")
        group("cinema", "cinema", "spettacoli", "cultura")
        group("theatre", "teatro", "spettacoli", "cultura")
        group("ferry_terminal marina", "porto", "trasporti")
        group("doctor", "salute")
        group("estate_agent", "immobiliare", "ufficio")
        group("it software", "informatica", "ufficio")
        group("lawyer accountant", "professionisti", "ufficio")
        group("cemetery grave_yard", "cimitero")
        group("fort castle ruins archaeological_site monument", "storia", "cultura")
        group("tourist_information information", "turismo")
        group("daycare childcare", "bambini", "istruzione")
    }
    private val byCategory = mapOf(
        "shop" to "negozio", "amenity" to "servizi", "public_transport" to "trasporti",
        "leisure" to "tempo libero", "tourism" to "turismo", "office" to "ufficio",
        "historic" to "storia", "aeroway" to "aeroporto", "craft" to "artigianato",
        "natural" to "natura", "healthcare" to "salute", "railway" to "ferrovia",
        "place" to "luogo", "landuse" to "area", "building" to "edificio",
        "club" to "associazione", "emergency" to "emergenza", "man_made" to "infrastrutture",
        "highway" to "trasporti",
    )

    fun from(place: PublicPlace): Set<String> = classify(place.name, place.category, place.type, place.brand)

    /**
     * A saved name can identify a brand without identifying a branch. Intersect the labels
     * across matching businesses and keep no location data. Do not guess a category for an
     * ambiguous name, a personal nickname, or a common short abbreviation.
     */
    fun recurringTags(places: List<PublicPlace>, names: Collection<String>): Map<String, Set<String>> {
        val keys = names.map(::key).filterTo(hashSetOf()) { it.length >= 3 }
        if (keys.isEmpty()) return emptyMap()
        val index = recurringIndex(places)
        return buildMap { for (word in keys) index[word]?.let { put(word, it) } }
    }

    private var indexed: java.lang.ref.WeakReference<List<PublicPlace>>? = null
    private var common: Map<String, Set<String>> = emptyMap()

    // The immutable public snapshot changes only after an update. Keep no personal names here.
    @Synchronized private fun recurringIndex(places: List<PublicPlace>): Map<String, Set<String>> {
        if (indexed?.get() === places) return common
        val first = HashMap<String, PublicPlace>()
        val result = HashMap<String, Set<String>>()
        for (place in places) {
            if (place.missingSince != 0L || place.name.isBlank()) continue
            val business = key(place.brand)
            val label = key(place.name)
            for (word in listOf(business, label).distinct()) {
                if (word.length < 3) continue
                val other = first.putIfAbsent(word, place)
                if (other == null && business != word) continue
                val current = classify(word, place.category, place.type, word)
                val previous = result[word] ?: other?.let { classify(word, it.category, it.type, word) }
                result[word] = previous?.intersect(current) ?: current
            }
        }
        indexed = java.lang.ref.WeakReference(places)
        common = result.filterValues { it.size > 1 }
        return common
    }

    fun fromSaved(name: String, metadata: String?, match: PublicPlace?,
        recurring: Map<String, Set<String>> = emptyMap()): Set<String> {
        if (match != null) return from(match)
        val label = key(name)
        if (label in setOf("casa", "home", "hjem")) return setOf("casa")
        if (label in setOf("lavoro", "work", "arbejde")) return setOf("lavoro")
        val info = metadata?.let { runCatching { JSONObject(it) }.getOrNull() }
        val category = info?.optString("category").orEmpty()
        val type = info?.optString("type").orEmpty()
        val brand = info?.optJSONObject("extratags")?.optString("brand").orEmpty()
        // A reverse geocoder can return the building next door. Only trust a matching business.
        val named = key(info?.optString("name").orEmpty())
        val knownProvider = info?.has("catalog_id") == true
        if (knownProvider || (named.isNotBlank() && (named == label || key(brand) == label) &&
            (category in byCategory || type in byType))) return classify(name, category, type, brand)
        recurring[label]?.let { return it }
        val words = label.split(' ').toSet()
        val inferred = when {
            words.any { it in groceries } -> "supermarket"
            words.any { it in setOf("restaurant", "ristorante", "pizzeria", "burger") } -> "restaurant"
            words.any { it in setOf("cafe", "café", "kaffe", "caffè") } -> "cafe"
            words.any { it in setOf("farmacia", "apotek", "pharmacy") } -> "pharmacy"
            words.any { it in setOf("hotel", "albergo") } -> "hotel"
            words.any { it in setOf("fitness", "gym", "palestra") } -> "fitness_centre"
            words.any { it in setOf("station", "stazione", "metro") } -> "station"
            words.any { it in setOf("park", "parco", "parken") } -> "park"
            words.any { it in setOf("museum", "museo") } -> "museum"
            words.any { it in setOf("library", "biblioteca", "bibliotek") } -> "library"
            words.any { it in setOf("school", "scuola", "skole") } -> "school"
            words.any { it in setOf("hospital", "ospedale") } -> "hospital"
            words.any { it in setOf("bageri", "bakery", "panificio") } -> "bakery"
            words.any { it in setOf("bar", "pub") } -> "bar"
            else -> ""
        }
        return classify(name, "", inferred, words.firstOrNull { it in chains }.orEmpty())
    }

    private val chains = setOf("netto", "føtex", "bilka", "lidl", "aldi", "coop", "rema", "rema1000", "meny", "365discount")
    private val groceries = chains + setOf("supermarket", "supermarked", "supermercato", "alimentari")

    private fun classify(name: String, category: String, type: String, brand: String): Set<String> = buildSet {
        val business = key(brand.ifBlank { if (category.isNotEmpty() || type == "supermarket") name else "" })
        if (business.length in 2..48 && business.any(Char::isLetter)) add(business)
        addAll(byType[type].orEmpty())
        if (type !in byType && type.isNotEmpty()) key(type).takeIf(String::isNotEmpty)?.let(::add)
        if (category == "shop" || type !in byType) byCategory[category]?.let(::add)
        if (isEmpty()) {
            val label = key(name)
            add(when (label) {
                "", "google maps place", "luogo google maps" -> "da classificare"
                else -> label.take(48).trim().takeIf { it.any(Char::isLetter) } ?: "da classificare"
            })
        }
    }
}
