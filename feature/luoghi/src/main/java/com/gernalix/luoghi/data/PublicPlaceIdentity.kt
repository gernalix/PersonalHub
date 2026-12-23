package com.gernalix.luoghi.data

import com.gernalix.luoghi.capsules.geometadata.PlaceGeoMetadataCodec
import com.gernalix.personalhub.core.location.PublicPlace
import com.gernalix.personalhub.core.location.PublicPlaceCatalog
import java.util.UUID
import org.json.JSONObject

internal const val PUBLIC_METADATA_SOURCE = "OpenStreetMap / Fødevarestyrelsen"

internal fun PublicPlaceCatalog.matchingVenue(place: PlaceEntity, aliases: Collection<String>): PublicPlace? {
    val lat = place.lat ?: return null
    val lon = place.lon ?: return null
    return nearby(lat, lon, 60.0, venuesOnly = false)
        .singleOrNull { it.missingSince == 0L && it.isSamePlace(place, aliases) }
}

/** Stable across catalog updates, including a change of display name or street number. */
internal val PublicPlace.savedUuid: String
    get() = UUID.nameUUIDFromBytes("PersonalHub/Places/$id".toByteArray()).toString()

internal fun PublicPlace.isSamePlace(place: PlaceEntity, aliases: Collection<String>): Boolean {
    if (place.uuid == savedUuid) return true
    // Include archived and opted-out matches when excluding a public fence.
    val distance = PlaceIdentity.distanceMeters(latitude, longitude, place) ?: return false
    if (distance > 60.0 || name.isBlank()) return false
    val active = if (place.archived) place.copy(archived = false) else place
    if (PlaceIdentity.matches(name, address, latitude, longitude, active, aliases)) return true
    // A full country/postcode and a street-only label may refer to the same entrance.
    val street = PlaceIdentity.normalize(address.substringBefore(','))
    return distance <= 25.0 && street.isNotEmpty() &&
        street == PlaceIdentity.normalize(place.address?.substringBefore(',')) &&
        (listOf(place.nickname) + aliases).any { PlaceIdentity.normalize(it) == PlaceIdentity.normalize(name) }
}

internal fun PublicPlace.snapshot(place: PlaceEntity): PlaceGeoMetadataEntity {
    val json = JSONObject().put("catalog_id", id).put("name", title).put("category", category)
        .put("type", type).put("display_name", displayName).put("branch", branch)
        .put("lat", latitude).put("lon", longitude).put("extent_m", extentM)
        .put("address", JSONObject().put("formatted", address)).put("extratags", JSONObject(attributes))
    return PlaceGeoMetadataCodec.found(place, json.toString()).copy(source = PUBLIC_METADATA_SOURCE)
}

internal val PublicPlace.fenceRadius: Double get() = radiusM.toDouble()
