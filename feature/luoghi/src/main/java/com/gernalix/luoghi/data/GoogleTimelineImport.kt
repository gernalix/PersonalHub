package com.gernalix.luoghi.data

import android.content.Context
import androidx.room.withTransaction
import com.gernalix.luoghi.capsules.checkin.PlaceEventTypes
import com.gernalix.luoghi.capsules.geofence.PlaceGeofenceReceiver
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Read-only import of Google Timeline and Maps My Activity; the original JSON is never modified. */
object GoogleTimelineImport {
    private const val SOURCE = "Google Timeline"
    private const val MAPS_SOURCE = "Google Maps"
    private const val LINK_TYPE = "google_place_id"
    private const val MAX_BYTES = 48 * 1024 * 1024
    private const val MAX_SEGMENTS = 100_000
    private val COORDINATES = Regex("""^\s*(-?\d+(?:\.\d+)?)°?,\s*(-?\d+(?:\.\d+)?)°?\s*$""")
    private val GOOGLE_ID = Regex("[A-Za-z0-9_-]{10,300}")

    data class Visit(
        val externalId: String,
        val startMs: Long,
        val endMs: Long,
        val lat: Double,
        val lon: Double,
        val name: String?,
        val address: String?,
    ) {
        val placeUuid: String get() = stableUuid("place:$externalId")
        val sessionUuid: String get() = stableUuid("session:$externalId:$startMs:$endMs")
        fun eventUuid(type: String): String = stableUuid("event:$externalId:$startMs:$endMs:$type")
    }

    internal data class ImportedPlace(
        val externalId: String,
        val lat: Double,
        val lon: Double,
        val name: String?,
        val address: String? = null,
        val visit: Visit? = null,
    ) {
        val placeUuid: String get() = stableUuid("place:$externalId")
    }

    data class Result(val places: Int, val visits: Int, val skipped: Int, val backupFile: String?)

    private fun stableUuid(identity: String): String = UUID.nameUUIDFromBytes(
        ("GoogleTimeline:v1:" + identity).toByteArray(Charsets.UTF_8),
    ).toString()

    /** Can be tested without touching a device, application database or credentials. */
    fun parse(content: String): Pair<List<Visit>, Int> {
        val segments = JSONObject(content).optJSONArray("semanticSegments")
            ?: error("Not a Google Timeline semanticSegments export")
        require(segments.length() in 1..MAX_SEGMENTS) { "Invalid number of Timeline segments" }
        val records = LinkedHashMap<String, Visit>()
        var invalid = 0
        for (i in 0 until segments.length()) {
            val segment = segments.optJSONObject(i) ?: continue
            val visit = segment.optJSONObject("visit") ?: continue
            val candidate = visit.optJSONObject("topCandidate")
            val id = candidate?.optString("placeId").orEmpty().trim()
            val coordinates = candidate?.optJSONObject("placeLocation")
                ?.optString("latLng").orEmpty()
            val coords = COORDINATES.matchEntire(coordinates)
            val start = runCatching {
                OffsetDateTime.parse(segment.getString("startTime")).toInstant().toEpochMilli()
            }.getOrNull()
            val end = runCatching {
                OffsetDateTime.parse(segment.getString("endTime")).toInstant().toEpochMilli()
            }.getOrNull()
            if (!GOOGLE_ID.matches(id) || coords == null || start == null || end == null ||
                start <= 0L || end <= start
            ) {
                invalid++
                continue
            }
            val lat = coords.groupValues[1].toDoubleOrNull()
            val lon = coords.groupValues[2].toDoubleOrNull()
            if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() ||
                lat !in -90.0..90.0 || lon !in -180.0..180.0
            ) {
                invalid++
                continue
            }
            fun metadata(field: String, maxLength: Int): String? =
                candidate?.optString(field).orEmpty().trim().takeIf {
                    it.isNotBlank() && !it.equals("null", true) &&
                        !it.contains("before you continue", ignoreCase = true) &&
                        !it.contains("consent.google", ignoreCase = true) &&
                        it.length <= maxLength
                }
            val value = Visit(id, start, end, lat, lon,
                metadata("placeName", 160), metadata("placeAddress", 600))
            if (records.putIfAbsent(value.sessionUuid, value) != null) invalid++
        }
        require(records.isNotEmpty()) { "No valid Google Timeline visits found" }
        return records.values.toList() to invalid
    }

    /** Decode the destination pin from Maps My Activity. The viewport and activity location
     * only describe where the map or search was open and cannot identify the destination. */
    internal fun parseMapsSearches(entries: JSONArray): Pair<List<ImportedPlace>, Int> {
        require(entries.length() in 1..MAX_SEGMENTS) { "Invalid number of Maps activity records" }
        val places = linkedMapOf<String, ImportedPlace>()
        var skipped = 0
        for (index in 0 until entries.length()) {
            val place = entries.optJSONObject(index)?.let(::mapsSearchPlace)
            if (place == null || places.putIfAbsent(place.externalId, place) != null) skipped++
        }
        require(places.isNotEmpty()) { "No Maps searches with a destination pin found" }
        return places.values.toList() to skipped
    }

    private val mapsSearchTitle = Regex("^(?:Searched for|Hai cercato|Cercato) +(.+)$", RegexOption.IGNORE_CASE)

    private fun mapsSearchPlace(entry: JSONObject): ImportedPlace? {
        val name = mapsSearchTitle.matchEntire(entry.optString("title").trim())
            ?.groupValues?.get(1)?.takeIf { it.isNotBlank() && it.length <= 160 } ?: return null
        val products = entry.optJSONArray("products")
        if (!entry.optString("header").equals("Maps", true) &&
            (0 until (products?.length() ?: 0)).none { products?.optString(it).equals("Maps", true) }) return null
        val url = entry.optString("titleUrl").takeIf { it.length <= 2_048 }
            ?.let { runCatching { URI(it) }.getOrNull() } ?: return null
        if (url.scheme != "https" && url.scheme != "http") return null
        val host = url.host?.lowercase() ?: return null
        if (host !in setOf("www.google.com", "google.com", "maps.google.com") || url.rawUserInfo != null) return null
        val path = url.path.orEmpty().trimEnd('/')
        val searchPath = path == "/maps/search" || path.startsWith("/maps/search/")
        val legacyPath = path == "/maps" || (host == "maps.google.com" && path.isEmpty())
        if (!searchPath && !legacyPath) return null
        val parameters = url.rawQuery.orEmpty().split('&').mapNotNull { part ->
            if ('=' !in part) null else part.substringBefore('=') to
                URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8.name())
        }.groupBy({ it.first }, { it.second })
        val queries = parameters["query"].orEmpty() + parameters["q"].orEmpty()
        if (queries.size > 1 || parameters["query_place_id"].orEmpty().size > 1) return null
        val target = queries.singleOrNull()
            ?: path.takeIf { it.startsWith("/maps/search/") }?.removePrefix("/maps/search/")
        val coords = target?.let(COORDINATES::matchEntire) ?: return null
        val lat = coords.groupValues[1].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
        val lon = coords.groupValues[2].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
        val id = parameters["query_place_id"]?.singleOrNull()?.takeIf(GOOGLE_ID::matches)
            ?: "pin:${if (lat == 0.0) 0.0 else lat}:${if (lon == 0.0) 0.0 else lon}"
        return ImportedPlace(id, lat, lon, name)
    }

    private fun readBounded(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(out.size() + count <= MAX_BYTES) { "Timeline file exceeds size limit" }
            out.write(buffer, 0, count)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    // Visibility never changes identity. Only the matching projection ignores the active filter.
    private fun identity(place: PlaceEntity) = if (place.archived) place.copy(archived = false) else place

    /** Conservative identity match; ambiguous results are never guessed. */
    internal fun matchExistingPlace(record: Visit, places: Collection<PlaceEntity>,
                                    aliases: Collection<PlaceAliasEntity> = emptyList()): String? =
        PlaceIdentity.candidates(record.name, record.address, record.lat, record.lon, places.map(::identity), aliases)
            .singleOrNull()?.uuid

    private class PlaceMatchIndex(places: Collection<PlaceEntity>, aliases: Collection<PlaceAliasEntity>) {
        private val byId = places.associateBy { it.uuid }.toMutableMap()
        private val aliasesById = aliases.groupBy { it.placeUuid }.mapValues { it.value.toMutableList() }.toMutableMap()
        private val byName = mutableMapOf<String, MutableSet<String>>()

        private fun key(name: String?) = PlaceIdentity.normalize(name).substringBefore(" ")
        private fun index(name: String?, uuid: String) {
            byName.getOrPut(key(name)) { mutableSetOf() }.add(uuid)
        }

        init {
            places.forEach { index(it.nickname, it.uuid) }
            aliases.filter { it.appScope == null || it.appScope == SOURCE }
                .forEach { index(it.alias, it.placeUuid) }
        }
        fun put(place: PlaceEntity) {
            byId[place.uuid] = place
            index(place.nickname, place.uuid)
        }
        fun addAlias(alias: PlaceAliasEntity) {
            aliasesById.getOrPut(alias.placeUuid) { mutableListOf() }.add(alias)
            index(alias.alias, alias.placeUuid)
        }
        fun hasAlias(uuid: String, name: String): Boolean =
            aliasesById[uuid].orEmpty().any { it.alias == name && (it.appScope == null || it.appScope == SOURCE) }
        fun find(record: ImportedPlace): String? {
            val ids = byName[key(record.name)].orEmpty()
            return PlaceIdentity.candidates(record.name, record.address, record.lat, record.lon,
                ids.mapNotNull(byId::get).map(::identity), ids.flatMap { aliasesById[it].orEmpty() }).singleOrNull()?.uuid
        }
    }

    private fun importedName(current: PlaceEntity, record: ImportedPlace): PlaceEntity? {
        if (current.sourceApp != SOURCE && current.sourceApp != MAPS_SOURCE) return null
        val name = if (current.nickname == "Google Maps place" && record.name != null) {
            record.name
        } else current.nickname
        val address = current.address ?: record.address
        return if (name != current.nickname || address != current.address) {
            current.copy(nickname = name, address = address, updatedAt = System.currentTimeMillis())
        } else null
    }

    private data class ExistingVisit(val placeUuid: String, val startMs: Long, val endMs: Long)

    private fun existingVisits(events: List<PlaceEventEntity>): MutableSet<ExistingVisit> =
        events.groupBy { it.sessionUuid }.values.mapNotNull { eventsInSession ->
            val start = eventsInSession.firstOrNull { it.eventType == PlaceEventTypes.CHECK_IN }
            val end = eventsInSession.firstOrNull { it.eventType == PlaceEventTypes.CHECK_OUT }
            if (start != null && end != null && start.placeId == end.placeId &&
                end.timestamp > start.timestamp
            ) ExistingVisit(start.placeId, start.timestamp, end.timestamp) else null
        }.toMutableSet()

    /** One validated rollback backup and one transaction; repeated imports are idempotent. */
    suspend fun importFrom(context: Context, stream: InputStream): Result =
        withContext(Dispatchers.IO) {
            val content = readBounded(stream)
            val (records, rejected) = if (content.trimStart().startsWith('[')) {
                parseMapsSearches(JSONArray(content))
            } else {
                val (visits, skipped) = parse(content)
                visits.map { ImportedPlace(it.externalId, it.lat, it.lon, it.name, it.address, it) } to skipped
            }
            val app = context.applicationContext
            val database = PersonalHubDatabase.get(app)
            val dao = database.placeDao()
            val summary = DatabaseMutationCoordinator.mutex.withLock {
                val oldEvents = dao.listEvents()
                val oldPlaces = dao.listAllPlacesForBackup()
                val oldLinks = dao.listLinksForBackup()
                val oldAliases = dao.listAliasesForBackup()
                val oldEventIds = oldEvents.mapTo(hashSetOf()) { it.eventUuid }
                val linkIndex = oldLinks.filter {
                    it.ownerApp == SOURCE && it.ownerType == LINK_TYPE
                }.groupBy { it.ownerId }
                require(linkIndex.values.all { group ->
                    group.map { it.placeUuid }.distinct().size == 1
                }) { "Ambiguous Google Timeline place link in existing database" }
                val linked = linkIndex.mapValues { it.value.first().placeUuid }
                val current = oldPlaces.associateBy { it.uuid }
                val pendingEvents = records.any { record ->
                    record.visit?.let {
                        it.eventUuid(PlaceEventTypes.CHECK_IN) !in oldEventIds ||
                            it.eventUuid(PlaceEventTypes.CHECK_OUT) !in oldEventIds
                    } == true
                }
                val missingLinks = records.any { it.externalId !in linked }
                val staleMetadata = records.any { visit ->
                    val existing = (linked[visit.externalId] ?: visit.placeUuid)
                        .let(current::get)
                    existing != null && importedName(existing, visit) != null
                }
                val aliasesByPlace = oldAliases.filter { it.appScope == null || it.appScope == SOURCE }
                    .groupBy({ it.placeUuid }, { it.alias })
                val missingAliases = records.any { record ->
                    val place = current[linked[record.externalId] ?: record.placeUuid]
                    val name = record.name
                    place != null && name != null && name != place.nickname &&
                        name !in aliasesByPlace[place.uuid].orEmpty()
                }
                if (!pendingEvents && !missingLinks && !staleMetadata && !missingAliases) {
                    return@withLock Result(0, 0, rejected + records.size, null)
                }
                val original = DatabaseVault.backupCurrent(app)
                val saved = File(app.noBackupFilesDir,
                    "timeline-pre-import-" + System.currentTimeMillis() + ".db")
                try {
                    FileInputStream(original).use { input ->
                        FileOutputStream(saved).use { output ->
                            input.copyTo(output)
                            output.fd.sync()
                        }
                    }
                    require(saved.length() == original.length() && saved.length() > 0L) {
                        "Timeline pre-import backup incomplete"
                    }
                    fun digest(file: File): ByteArray {
                        val d = java.security.MessageDigest.getInstance("SHA-256")
                        FileInputStream(file).use { fileStream ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = fileStream.read(buffer)
                                if (count < 0) break
                                d.update(buffer, 0, count)
                            }
                        }
                        return d.digest()
                    }
                    require(digest(saved).contentEquals(digest(original))) {
                        "Timeline pre-import backup integrity mismatch"
                    }
                } catch (failure: Exception) {
                    saved.delete()
                    throw failure
                }

                var places = 0
                var imported = 0
                var skipped = rejected
                database.withTransaction {
                    val placesById = oldPlaces.associateBy { it.uuid }.toMutableMap()
                    val placeMatches = PlaceMatchIndex(oldPlaces, oldAliases)
                    val externalLinks = linked.toMutableMap()
                    val eventUuids = oldEventIds.toMutableSet()
                    val knownVisits = existingVisits(oldEvents)
                    for (record in records) {
                        val placeUuid = externalLinks[record.externalId] ?: run {
                            val merged = database.openHelper.readableDatabase.query(
                                "SELECT canonical_id FROM hub_entity_aliases WHERE alias_canonical_id=?",
                                arrayOf(record.placeUuid),
                            ).use { if (it.moveToFirst()) it.getString(0) else null }
                            val chosen = merged ?: if (record.placeUuid in placesById) {
                                record.placeUuid
                            } else {
                                placeMatches.find(record) ?: record.placeUuid
                            }
                            if (chosen !in placesById) {
                                val created = PlaceEntity(
                                    uuid = chosen,
                                    nickname = record.name ?: "Google Maps place",
                                    address = record.address,
                                    lat = record.lat,
                                    lon = record.lon,
                                    sourceApp = if (record.visit == null) MAPS_SOURCE else SOURCE,
                                    archived = true,
                                )
                                dao.upsertPlace(created)
                                dao.putPlaceCollection(chosen, PlaceCollection.HISTORICAL.encode())
                                placesById[chosen] = created
                                placeMatches.put(created)
                                places++
                            }
                            dao.insertLink(PlaceLinkEntity(
                                placeUuid = chosen,
                                ownerApp = SOURCE,
                                ownerType = LINK_TYPE,
                                ownerId = record.externalId,
                            ))
                            externalLinks[record.externalId] = chosen
                            chosen
                        }
                        val place = requireNotNull(placesById[placeUuid]) {
                            "Timeline place link refers to missing place"
                        }
                        importedName(place, record)?.let {
                            dao.upsertPlace(it)
                            placesById[placeUuid] = it
                            placeMatches.put(it)
                        }

                        val display = placesById.getValue(placeUuid)
                        record.name?.takeIf { it != display.nickname && !placeMatches.hasAlias(placeUuid, it) }?.let {
                            val alias = PlaceAliasEntity(placeUuid = placeUuid, alias = it)
                            dao.insertAlias(alias)
                            placeMatches.addAlias(alias)
                        }

                        val historical = record.visit
                        if (historical == null) {
                            if (record.externalId in linked) skipped++
                            continue
                        }
                        val enter = historical.eventUuid(PlaceEventTypes.CHECK_IN)
                        val leave = historical.eventUuid(PlaceEventTypes.CHECK_OUT)
                        val visit = ExistingVisit(placeUuid, historical.startMs, historical.endMs)
                        if (enter in eventUuids || leave in eventUuids || visit in knownVisits) {
                            skipped++
                            continue
                        }
                        dao.insertEvent(PlaceEventEntity(
                            eventUuid = enter,
                            sessionUuid = historical.sessionUuid,
                            placeId = placeUuid,
                            eventType = PlaceEventTypes.CHECK_IN,
                            timestamp = historical.startMs,
                            lat = record.lat,
                            lon = record.lon,
                            source = SOURCE,
                        ))
                        dao.insertEvent(PlaceEventEntity(
                            eventUuid = leave,
                            sessionUuid = historical.sessionUuid,
                            placeId = placeUuid,
                            eventType = PlaceEventTypes.CHECK_OUT,
                            timestamp = historical.endMs,
                            lat = record.lat,
                            lon = record.lon,
                            source = SOURCE,
                        ))
                        eventUuids.add(enter)
                        eventUuids.add(leave)
                        knownVisits.add(visit)
                        imported++
                    }
                    if (imported > 0) dao.recalculateStatsBaselines()
                }
                Result(places, imported, skipped, saved.name)
            }
            if (summary.places > 0) PlaceGeofenceReceiver.requestRestore(app, refreshAnchor = true)
            summary
        }
}
