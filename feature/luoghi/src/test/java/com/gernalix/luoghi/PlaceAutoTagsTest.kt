package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.addressautocomplete.AddressAutocompleteRepository
import com.gernalix.luoghi.capsules.addressautocomplete.AddressSuggestionSource
import com.gernalix.luoghi.capsules.places.PlaceAutoTags
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.contracts.database.HubTagProvenance
import com.gernalix.personalhub.core.database.PersonalHubDatabase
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
            PlaceAutoTags.fromSaved(name, """{"name":"$name","category":"$category","type":"$type","extratags":{"brand":"$brand"}}""")
        assertEquals(grocery, tags("Netto Østerbro", "shop", "supermarket", "Netto"))
        assertEquals(setOf("alimentari", "negozio", "lidl"), tags("Lidl", "shop", "supermarket"))
        assertEquals(setOf("apotek", "farmacia", "salute"), tags("Apotek", "amenity", "pharmacy"))
        assertTrue("cultura" in tags("Library", "amenity", "library"))
        assertTrue("trasporti" in tags("Nørreport", "railway", "station"))
        assertTrue("istruzione" in tags("Skole", "amenity", "school"))
        assertEquals(setOf("casa"), PlaceAutoTags.fromSaved("Home", """{"type":"supermarket"}"""))
        assertEquals(grocery, PlaceAutoTags.fromSaved("Netto København", null))
        assertFalse("netto" in PlaceAutoTags.fromSaved("Nettopris", null))
    }

    @Test fun manualAddressSuggestionsDoNotCreatePlacesOrVisits() = runBlocking {
        val suggestions = AddressAutocompleteRepository(context)
        val streets = suggestions.search("Rådhuspladsen")
        assertTrue(streets.isNotEmpty())
        assertTrue(streets.all { it.source == AddressSuggestionSource.Copenhagen })
        assertNotNull(suggestions.resolve(streets.first()).latitude)
        assertTrue(dao.listAllPlacesForBackup().isEmpty())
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

    @Test fun savedPlacesKeepManualTagsAndRespectExplicitRemoval() = runBlocking {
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
        assertTrue(dao.observeGeoMetadata().first().isEmpty())
        val meta = com.gernalix.luoghi.capsules.geometadata.PlaceGeoMetadataCodec.found(place,
            """{"name":"Netto","category":"shop","type":"supermarket"}""")
        repo.setPlaceTags(place.uuid, listOf("Weekly"))
        repo.backfillAutoTags()
        repo.saveGeoMetadataIfUnchanged(meta)
        assertEquals(listOf("Weekly"), repo.tagsForPlace(place.uuid).map { it.name })
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun archivedPlaceIsNotReclassifiedUntilExplicitlyRestored() = runBlocking {
        val archived = PlaceEntity(nickname = "Bibliotek", archived = true)
        dao.upsertPlace(archived)
        assertTrue(repo.places.first().isEmpty())
        assertTrue(repo.classificationInputs.first().isEmpty())
        repo.backfillAutoTags()
        assertTrue(repo.tagsForPlace(archived.uuid).isEmpty())
        assertEquals(archived, dao.getPlace(archived.uuid))
        repo.archivePlace(archived.uuid, archived = false)
        assertEquals(archived.uuid, repo.classificationInputs.first().single().uuid)
        repo.backfillAutoTags()
        assertTrue(repo.tagsForPlace(archived.uuid).any { it.name == "biblioteca" })
        assertTrue(dao.listEvents().isEmpty())
    }

    @Test fun savedPlacesGetSemanticTagsWithoutInventingLocations() = runBlocking {
        val examples = mapOf(
            "Bakery" to setOf("panificio", "alimentari", "negozio"),
            "Pharmacy" to setOf("farmacia", "salute"),
            "Museum" to setOf("museo", "cultura"),
            "Rema 1000" to setOf("rema", "alimentari", "negozio"),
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
        assertEquals(4 * examples.size, all.size)
        for (place in all) {
            val tags = repo.tagsForPlace(place.uuid).map { it.name }.toSet()
            if (place.archived) assertTrue(tags.isEmpty())
            else assertTrue("${place.nickname} got $tags", tags.containsAll(examples.getValue(place.nickname)))
            assertNull(place.lat)
            assertNull(place.lon)
        }
        assertTrue(dao.observeGeoMetadata().first().isEmpty())
        assertTrue(dao.listEvents().isEmpty())
    }
}
