package com.gernalix.luoghi.data

import org.json.JSONObject

/** Operational visibility lives in places.archived. The profile-local marker distinguishes
 * history from the legacy manual archive and records explicit choices independently of origin. */
enum class PlaceCollection {
    SAVED, HISTORICAL, ARCHIVE;

    internal fun encode(): String = JSONObject().put("state", name).toString()
}

internal data class PlaceCollectionSnapshot(
    val places: List<PlaceEntity>,
    val historicalIds: Set<String>,
)

internal fun List<PlaceCollectionRow>.collectionSnapshot() = PlaceCollectionSnapshot(
    map { it.place },
    mapNotNullTo(mutableSetOf()) { row ->
        val json = row.collectionJson
        if (row.place.archived && json != null &&
            runCatching { JSONObject(json).optString("state") }.getOrNull() == PlaceCollection.HISTORICAL.name
        ) row.place.uuid else null
    },
)

internal fun PlaceEntity.collection(historicalIds: Set<String>): PlaceCollection = when {
    !archived -> PlaceCollection.SAVED
    uuid in historicalIds -> PlaceCollection.HISTORICAL
    else -> PlaceCollection.ARCHIVE
}
