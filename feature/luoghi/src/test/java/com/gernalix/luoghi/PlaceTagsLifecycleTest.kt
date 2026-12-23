package com.gernalix.luoghi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gernalix.luoghi.capsules.places.PlaceEditBaseline
import com.gernalix.luoghi.capsules.places.PlaceEditConflict
import com.gernalix.luoghi.capsules.places.PlaceEditRejected
import com.gernalix.luoghi.capsules.places.PlaceMutation
import com.gernalix.luoghi.capsules.places.PlacesCapsule
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceRepository
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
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
class PlaceTagsLifecycleTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    @Before fun before() { PersonalHubDatabase.resetForTests(); context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME) }
    @After fun after() { PersonalHubDatabase.resetForTests(); context.deleteDatabase(PersonalHubDatabase.DATABASE_NAME) }

    @Test fun namesRoundTripWithoutDuplicatingGlobalTagsAndCanBeCleared() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val repo = PlaceRepository(context, db)
        val tags = SharedTagEngine(db)
        val global = tags.getOrCreate(HubTagNamespaces.GLOBAL, "Shared")
        val personTag = tags.getOrCreate(HubTagNamespaces.PEOPLE, "Local")
        val id = repo.savePlace(null, "Cafe", null, null, null, 75.0, null, "test", tagNames = listOf("Local", " local "))
        val initial = repo.tagsForPlace(id)
        assertEquals(setOf("Local", "caffetteria", "ristorazione"), initial.map { it.name }.toSet())
        val local = initial.single { it.name == "Local" }
        assertNotEquals(personTag.id, local.id)
        assertEquals(HubTagNamespaces.PLACES, local.namespace)
        tags.assign(HubEntityRef("places", "place", id), listOf(global.id))
        repo.setPlaceTags(id, repo.tagsForPlace(id).map { it.name })
        assertEquals(initial.map { it.id }.toSet() + global.id, repo.tagsForPlace(id).map { it.id }.toSet())
        assertNull(db.hubTagDao().tag(HubTagNamespaces.PLACES, SharedTagEngine.normalize("Shared")))
        repo.setPlaceTags(id, emptyList())
        assertTrue(repo.tagsForPlace(id).isEmpty())
        assertNotNull(db.hubTagDao().tag(global.id))
        assertNotNull(db.hubTagDao().tag(personTag.id))
    }

    @Test fun renameArchiveRestoreAndBulkEditsPreserveIdentities() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val repo = PlaceRepository(context, db)
        val tags = SharedTagEngine(db)
        val first = repo.savePlace(null, "First", null, null, null, 75.0, null, "test", tagNames = listOf("Old"))
        val second = repo.savePlace(null, "Second", null, null, null, 75.0, null, "test")
        val tag = repo.tagsForPlace(first).single { it.name == "Old" }
        val firstAuto = repo.tagsForPlace(first).single { it.name == "first" }
        val secondAuto = repo.tagsForPlace(second).single { it.name == "second" }
        tags.rename(tag.id, "New")
        assertEquals(mapOf(tag.id to "New", firstAuto.id to "first"),
            repo.tagsForPlace(first).associate { it.id to it.name })
        repo.bulkAddPlaceTags(listOf(second, second), listOf(tag.id, tag.id))
        assertEquals(setOf(tag.id, secondAuto.id), repo.tagsForPlace(second).map { it.id }.toSet())
        tags.archive(tag.id, true)
        repo.setPlaceTags(first, listOf("New"))
        assertTrue(repo.tagsForPlace(first).single().archived)
        repo.bulkRemovePlaceTags(listOf(first, second), listOf(tag.id))
        assertTrue(repo.tagsForPlace(first).isEmpty())
        assertEquals(secondAuto.id, repo.tagsForPlace(second).single().id)
        repo.setPlaceTags(second, listOf("New"))
        assertEquals(tag.id, repo.tagsForPlace(second).single().id)
        assertFalse(repo.tagsForPlace(second).single().archived)
    }

    @Test fun failedTagWriteRollsBackThePlaceMutation() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val repo = PlaceRepository(context, db)
        val id = repo.savePlace(null, "Original", null, null, null, 75.0, null, "test")
        val original = repo.tagsForPlace(id).single()
        assertEquals("original", original.name)
        db.openHelper.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_test_tag BEFORE INSERT ON hub_tags WHEN NEW.name='Reject' BEGIN SELECT RAISE(ABORT,'synthetic tag write failure'); END")
        val result = runCatching { repo.savePlace(id, "Changed", null, null, null, 75.0, null, "test", tagNames = listOf("Reject")) }
        assertTrue(result.isFailure)
        assertEquals("Original", db.placeDao().getPlace(id)?.nickname)
        assertEquals(original.id, repo.tagsForPlace(id).single().id)
        assertNull(db.hubTagDao().tag(HubTagNamespaces.PLACES, SharedTagEngine.normalize("Reject")))
    }

    @Test fun editorRejectsDeletedAndChangedPlacesWithoutRecreatingOrOverwritingThem() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val repo = PlaceRepository(context, db)
        val editor = PlacesCapsule(repo)
        val dao = db.placeDao()
        val id = repo.savePlace(null, "Original", "Original address", null, null, 75.0, null, "test")
        val original = requireNotNull(dao.getPlace(id))
        val baseline = PlaceEditBaseline(original, emptyMap())
        val draft = mutation(original).copy(nickname = "Editor draft")

        repo.savePlace(id, "Newer", "Newer address", null, null, 75.0, null, "test")
        val latest = requireNotNull(dao.getPlace(id))
        val conflict = runCatching { editor.saveEdit(draft, baseline) }.exceptionOrNull() as PlaceEditRejected
        assertEquals(PlaceEditConflict.Changed, conflict.conflict)
        assertEquals(latest, dao.getPlace(id))

        assertEquals(PlaceDeleteResult.Deleted, repo.deletePlace(id))
        val missing = runCatching { editor.saveEdit(draft, baseline) }.exceptionOrNull() as PlaceEditRejected
        assertEquals(PlaceEditConflict.Missing, missing.conflict)
        assertNull(dao.getPlace(id))
    }

    @Test fun editorPreservesVisitMetadataAndRejectsConcurrentTagChangesAtomically() = runBlocking {
        val db = PersonalHubDatabase.get(context)
        val repo = PlaceRepository(context, db)
        val editor = PlacesCapsule(repo)
        val dao = db.placeDao()
        val id = repo.savePlace(null, "Original", null, null, null, null, null, null, tagNames = listOf("Initial"))
        val original = requireNotNull(dao.getPlace(id))
        val baseline = PlaceEditBaseline(original, repo.tagsForPlace(id).associate { it.id to it.name })
        dao.setPlaceFirstCheckInAtIfMissing(id, 12_345L)
        repo.setPlaceTags(id, listOf("Newer tag"))

        val draft = mutation(original).copy(nickname = "Updated name")
        val conflict = runCatching { editor.saveEdit(draft.copy(tagNames = setOf("Stale tag")), baseline) }
            .exceptionOrNull() as PlaceEditRejected
        assertEquals(PlaceEditConflict.Changed, conflict.conflict)
        assertEquals(original.nickname, dao.getPlace(id)?.nickname)
        assertEquals(listOf("Newer tag"), repo.tagsForPlace(id).map { it.name })

        assertEquals(id, editor.saveEdit(draft, baseline))
        val stored = requireNotNull(dao.getPlace(id))
        assertEquals("Updated name", stored.nickname)
        assertEquals(12_345L, stored.firstCheckInAtPlace)
        assertNull(stored.radiusM)
        assertNull(stored.sourceApp)
        assertEquals(listOf("Newer tag"), repo.tagsForPlace(id).map { it.name })
    }

    private fun mutation(place: PlaceEntity) = PlaceMutation(
        uuid = place.uuid, nickname = place.nickname, address = place.address, lat = place.lat, lon = place.lon,
        radiusM = place.radiusM, notes = place.notes, photoUri = place.photoUri,
        sourceApp = place.sourceApp.orEmpty(), tagNames = null,
    )
}
