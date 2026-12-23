package com.gernalix.luoghi.capsules.places

import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceCollection
import com.gernalix.luoghi.data.PlaceDeleteResult
import com.gernalix.luoghi.data.PlaceRepository
import kotlinx.coroutines.flow.Flow

data class PlaceMutation(
    val uuid: String?,
    val nickname: String,
    val address: String?,
    val lat: Double?,
    val lon: Double?,
    val radiusM: Double?,
    val notes: String?,
    val photoUri: String? = null,
    val sourceApp: String = "Luoghi",
    // A null value leaves existing assignments alone. An empty set clears them.
    val tagNames: Set<String>? = emptySet(),
    val publicPlaceId: String? = null,
    val explicitRadius: Boolean = radiusM != null,
)

internal data class PlaceEditBaseline(val place: PlaceEntity, val tagNamesById: Map<String, String>?)

internal enum class PlaceEditConflict { Missing, Changed, Duplicate }

internal class PlaceEditRejected(val conflict: PlaceEditConflict) : IllegalStateException(conflict.name)

class PlacesCapsule(private val repository: PlaceRepository) {
    internal val collectionSnapshot = repository.collectionSnapshot
    internal suspend fun changeCollection(uuid: String, destination: PlaceCollection) =
        repository.changeCollection(uuid, destination)

    val places: Flow<List<PlaceEntity>> = repository.places
    val geoMetadata = repository.geoMetadata
    internal val canonicalAliases = repository.canonicalAliases
    val tags = repository.placeTags
    val tagAssignments = repository.placeTagAssignments

    suspend fun tagsForPlace(placeUuid: String) = repository.tagsForPlace(placeUuid)
    suspend fun listTags() = repository.listPlaceTags()
    internal val classificationInputs get() = repository.classificationInputs
    internal suspend fun backfillAutoTags() = repository.backfillAutoTags()
    suspend fun bulkAddTags(placeUuids: Collection<String>, tagIds: Collection<String>) = repository.bulkAddPlaceTags(placeUuids, tagIds)
    suspend fun bulkRemoveTags(placeUuids: Collection<String>, tagIds: Collection<String>) = repository.bulkRemovePlaceTags(placeUuids, tagIds)

    suspend fun save(mutation: PlaceMutation): String = repository.savePlace(mutation)

    internal suspend fun saveEdit(mutation: PlaceMutation, baseline: PlaceEditBaseline): String =
        repository.savePlace(mutation, baseline)

    suspend fun delete(uuid: String): PlaceDeleteResult = repository.deletePlace(uuid)

    suspend fun archive(uuid: String) {
        repository.archivePlace(uuid, archived = true)
    }
}
