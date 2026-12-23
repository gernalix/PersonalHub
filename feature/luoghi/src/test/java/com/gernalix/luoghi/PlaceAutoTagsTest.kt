package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompleteRepository
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource
import com.gernalix.luoghi.capsules.places.PlaceAutoTags
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.contracts.database.HubTagProvenance
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.location.PublicPlace
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceAutoTagsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao get() = PersonalHubDatabase.get(context).placeDao()
    private val repo get() = PlaceRepository(context)
    private val grocery = setOf("netto", "alimentari", "negozio")

    @Before @After fun reset() {
        PersonalHubDatabase.resetForTests()
        context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME)
    }

    @Test fun classifyMultipleBusinessTypesAndPersonalPlaces() {
        fun tags(name: String, category: String, type: String, brand: String = "") =
            PlaceAutoTags.from(PublicPlace("n1", name, category, type, "", "", 55.67, 12.56,
                """{"brand":"$brand"}"""))
        assertEquals(grocery, tags("Netto Østerbro", "shop", "supermarket", "Netto"))
        assertEquals(setOf("alimentari", "negozio", "lidl"), tags("Lidl", "shop", "supermarket"))
        assertEquals(setOf("apotek", "farmacia", "salute"), tags("Apotek", "amenity", "pharmacy"))
        assertTrue("cultura" in tags("Library", "amenity", "library"))
        assertTrue("trasporti" in tags("Nørreport", "railway", "station"))
        assertTrue("istruzione" in tags("Skole", "amenity", "school"))
        assertEquals(setOf("casa"), PlaceAutoTags.fromSaved("Home", """{"type":"supermarket"}""", null))
        assertEquals(grocery, PlaceAutoTags.fromSaved("Netto København", null, null))
        assertFalse("netto" in PlaceAutoTags.fromSaved("Nettopris", null, null))
    }

    @Test fun fullPublicAssetHasCoordinatesAndTagsAndOfflineAutocomplete() = runBlocking {
        val catalog = PublicPlaceCatalog.get(context)
        assertTrue(catalog.places.size >= 25_000)
        assertEquals(catalog.places.size, catalog.places.distinctBy { it.id }.size)
        val stores = catalog.places.filter { it.name == "Netto" }
        assertTrue(stores.size >= 150)
        for (place in catalog.places) {
            val tags = PlaceAutoTags.from(place)
            assertTrue(place.id, tags.isNotEmpty() && tags.all { it.isNotBlank() })
            if (place.name == "Netto" || place.brand == "Netto") assertTrue(place.id, tags.containsAll(grocery))
        }
        assertTrue(catalog.places.map { it.type }.distinct().size > 500)
        val suggestions = AddressAutocompleteRepository(context)
        val streets = suggestions.search("Christians")
        assertTrue(streets.toString(), streets.any { it.source == AddressSuggestionSource.Copenhagen })
        val venue = suggestions.search("Netto Axel Heides").single()
        assertEquals(AddressSuggestionSource.PublicPlace, venue.source)
        assertEquals("osm:n677512543", venue.placeId)
        val location = suggestions.resolve(venue)
        assertTrue(location.address.startsWith("Axel Heides Gade 7C"))
        assertEquals(55.6601982, location.latitude!!, 0.00001)
        assertEquals(12.5727309, location.longitude!!, 0.00001)
    }

    @Test fun localMatchPrecedesReverseLookupAndSurvivesDelayedResponse() = runBlocking {
        val shop = PlaceEntity(nickname = "Netto", lat = 55.6601982, lon = 12.5727309, radiusM = 75.0)
        dao.upsertPlace(shop)
        val local = requireNotNull(repo.localMetadata(shop))
        assertTrue(local.rawJson.contains("osm:n677512543"))
        assertNull(repo.localMetadata(shop.copy(nickname = "Wrong place")))
        assertNull(repo.localMetadata(shop.copy(lat = null, lon = null)))
        repo.saveGeoMetadataIfUnchanged(local)
        repo.saveGeoMetadataIfUnchanged(local.copy(source = "OpenStreetMap/Nominatim",
            rawJson = """{"name":"Netto","category":"leisure","type":"park"}"""))
        assertEquals(local.rawJson, dao.observeGeoMetadata().first().single().rawJson)
        assertEquals(35.0, dao.getPlace(shop.uuid)?.radiusM)
        assertEquals(grocery, repo.tagsForPlace(shop.uuid).map { it.name }.toSet())
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun verifiedMetadataAdjustsTheDefaultRadiusButRespectsManualValues() = runBlocking {
        val place = PlaceEntity(nickname = "Green Meadows", lat = 55.66, lon = 12.57, radiusM = 75.0)
        val manual = place.copy(uuid = "custom", radiusM = 44.0)
        for (current in listOf(place, manual)) {
            dao.upsertPlace(current)
            val row = com.gernalix.luoghi.capsules.geometadata.PlaceGeoMetadataCodec.found(current,
                """{"name":"Green Meadows","category":"leisure","type":"park"}""")
            repo.saveGeoMetadataIfUnchanged(row)
            assertTrue(repo.tagsForPlace(current.uuid).any { it.name == "parco" })
        }
        assertEquals(180.0, dao.getPlace(place.uuid)?.radiusM)
        assertEquals(44.0, dao.getPlace(manual.uuid)?.radiusM)
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun existingImportedPlacesKeepManualTagsAndRespectExplicitRemoval() = runBlocking {
        val place = PlaceEntity(nickname = "Netto", lat = 55.6601982, lon = 12.5727309)
        val gym = PlaceEntity(nickname = "Fitness Club")
        dao.upsertPlace(place)
        dao.upsertPlace(gym)
        repo.setPlaceTags(place.uuid, listOf("Weekly", "ALIMENTARI"))
        repo.backfillAutoTags()
        val tags = repo.tagsForPlace(place.uuid)
        assertEquals(setOf("Weekly", "ALIMENTARI", "netto", "negozio"), tags.map { it.name }.toSet())
        val assigned = repo.placeTagAssignments.first().associateBy { it.tagId }
        for (tag in tags) {
            val provenance = if (tag.name == "Weekly" || tag.name == "ALIMENTARI") HubTagProvenance.MANUAL
                else HubTagProvenance.AUTOMATIC
            assertEquals(provenance, assigned[tag.id]?.provenance)
        }
        assertTrue(repo.tagsForPlace(gym.uuid).any { it.name == "palestra" })
        val meta = dao.observeGeoMetadata().first().single()
        assertTrue(meta.rawJson.contains("opening_hours"))
        assertTrue(meta.rawJson.contains("osm:n677512543"))
        repo.setPlaceTags(place.uuid, listOf("Weekly"))
        repo.backfillAutoTags()
        repo.saveGeoMetadataIfUnchanged(meta)
        assertEquals(listOf("Weekly"), repo.tagsForPlace(place.uuid).map { it.name })
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun archivedOnlyImportIsVisibleToClassificationButStaysOutOfTheActiveList() = runBlocking {
        val archived = PlaceEntity(nickname = "Bibliotek", archived = true)
        dao.upsertPlace(archived)
        assertTrue(repo.places.first().isEmpty())
        assertEquals(archived.uuid, repo.classificationInputs.first().single().uuid)
        repo.backfillAutoTags()
        assertTrue(repo.tagsForPlace(archived.uuid).any { it.name == "biblioteca" })
        assertTrue(requireNotNull(dao.getPlace(archived.uuid)).archived)
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun importsAcrossCategoriesGetSemanticTagsWithoutInventingLocations() = runBlocking {
        val examples = mapOf(
            "Lagkagehuset" to setOf("lagkagehuset", "panificio", "alimentari", "negozio"),
            "Normal" to setOf("normal", "cura personale", "negozio"),
            "Nordea" to setOf("nordea", "banca"),
            "Imerco" to setOf("imerco", "casa", "negozio"),
            "McDonald's" to setOf("mcdonald s", "ristorante", "ristorazione"),
            "Rema 1000" to setOf("rema 1000", "alimentari", "negozio"),
            "Bibliotek" to setOf("biblioteca", "cultura"),
            "Scuola" to setOf("istruzione"),
            "Home" to setOf("casa"),
            "Work" to setOf("lavoro"),
        )
        repeat(4) { batch ->
            for (name in examples.keys) dao.upsertPlace(PlaceEntity(nickname = name, archived = batch == 0))
        }
        repo.backfillAutoTags()
        val all = dao.listAllPlacesForBackup()
        assertEquals(40, all.size)
        for (place in all) {
            val tags = repo.tagsForPlace(place.uuid).map { it.name }.toSet()
            assertTrue("${place.nickname} got $tags", tags.containsAll(examples.getValue(place.nickname)))
            assertNull(place.lat)
            assertNull(place.lon)
        }
        assertTrue(dao.observeGeoMetadata().first().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun selectedVenueUsesOriginalBusinessEvenWithCustomNickname() = runBlocking {
        val venue = requireNotNull(PublicPlaceCatalog.get(context).find("osm:n677512543"))
        val id = repo.savePlace(PlaceMutation(null, "My store", venue.address, venue.latitude,
            venue.longitude, 40.0, null, publicPlaceId = venue.id))
        assertEquals(grocery, repo.tagsForPlace(id).map { it.name }.toSet())
        assertTrue(dao.placesNeedingGeoMetadata(5).isEmpty())
        assertEquals("My store", dao.getPlace(id)?.nickname)
        assertEquals("OpenStreetMap / Fødevarestyrelsen", dao.observeGeoMetadata().first().single().source)
    }
}
