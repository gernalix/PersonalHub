package com.gernalix.luoghi.data

/** Personal collections share a single source of truth in places.archived. */
enum class PlaceCollection { SAVED, ARCHIVE }

internal fun PlaceEntity.collection() = if (archived) PlaceCollection.ARCHIVE else PlaceCollection.SAVED
