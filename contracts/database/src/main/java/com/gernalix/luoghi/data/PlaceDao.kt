package com.gernalix.luoghi.data

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

data class PlaceCollectionRow(@Embedded val place: PlaceEntity, val collectionJson: String?)

private const val ACTIVE_RULES = """
    SELECT c.* FROM place_geofence_configs c JOIN places p ON p.uuid = c.place_uuid
    WHERE c.enabled = 1 AND p.archived = 0 AND NOT EXISTS (
        SELECT 1 FROM place_geofence_transition_log l WHERE l.place_uuid = c.place_uuid
        AND l.transition = 'USER_OPT_OUT' AND l.bucket = 0
    )
"""

data class PlaceVisitHubRow(
    @ColumnInfo(name = "stable_id") val stableId: String,
    @ColumnInfo(name = "place_id") val placeId: String,
    @ColumnInfo(name = "place_name") val placeName: String,
    @ColumnInfo(name = "start_ms") val startMs: Long,
    @ColumnInfo(name = "end_ms") val endMs: Long?,
)

data class CheckInAttemptWithPlaceName(
    val id: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "finished_at") val finishedAt: Long?,
    val source: String,
    val stage: String,
    val outcome: String,
    val lat: Double?,
    val lon: Double?,
    @ColumnInfo(name = "accuracy_m") val accuracyM: Double?,
    @ColumnInfo(name = "selected_place_id") val selectedPlaceId: String?,
    @ColumnInfo(name = "matched_place_id") val matchedPlaceId: String?,
    @ColumnInfo(name = "place_name") val placeName: String?,
    @ColumnInfo(name = "error_code") val errorCode: String?,
    @ColumnInfo(name = "error_message") val errorMessage: String?,
)

data class CheckInAttemptDiagnostic(
    @Embedded val attempt: CheckInAttemptWithPlaceName,
    @Relation(
        parentColumn = "id",
        entityColumn = "attempt_id",
    )
    val candidates: List<CheckInAttemptCandidateEntity>,
)

/** Inputs for local classification, including archived imports. No notes or photos needed. */
data class PlaceClassificationInput(val uuid: String, val nickname: String, val lat: Double?, val lon: Double?)

@Dao
interface PlaceDao {
    @Query("""
        SELECT p.*, h.json AS collectionJson FROM places p
        LEFT JOIN hub_preferences h ON h.namespace = 'places.collection.v1:' || p.uuid
        ORDER BY p.updated_at DESC, p.nickname COLLATE NOCASE ASC
    """)
    fun observePlaceCollections(): Flow<List<PlaceCollectionRow>>

    @Query("UPDATE places SET archived = :inactive WHERE uuid = :uuid AND archived <> :inactive")
    suspend fun setPlaceInactive(uuid: String, inactive: Boolean): Int

    @Query("INSERT OR REPLACE INTO hub_preferences(namespace, json) VALUES ('places.collection.v1:' || :uuid, :state)")
    suspend fun putPlaceCollection(uuid: String, state: String)

    @Query("SELECT alias_canonical_id FROM hub_entity_aliases WHERE canonical_id IN (SELECT uuid FROM places)")
    suspend fun mergedPlaceIds(): List<String>


    @Query("SELECT uuid, nickname, lat, lon FROM places ORDER BY uuid")
    fun observeClassificationInputs(): Flow<List<PlaceClassificationInput>>

    @Query("SELECT * FROM places WHERE archived = 0 ORDER BY updated_at DESC, nickname COLLATE NOCASE ASC")
    fun observePlaces(): Flow<List<PlaceEntity>>

    @Query("SELECT * FROM places WHERE archived = 0 ORDER BY updated_at DESC, nickname COLLATE NOCASE ASC")
    suspend fun listPlaces(): List<PlaceEntity>

    @Query("""
        SELECT * FROM places
        WHERE archived = 0
          AND (:query = '' OR instr(lower(nickname), lower(:query)) > 0 OR instr(lower(COALESCE(address, '')), lower(:query)) > 0
            OR EXISTS (SELECT 1 FROM place_aliases AS a WHERE a.place_uuid = places.uuid
              AND (a.app_scope IS NULL OR a.app_scope = 'Google Timeline')
              AND instr(lower(a.alias), lower(:query)) > 0))
        ORDER BY updated_at DESC, nickname COLLATE NOCASE ASC, uuid ASC
        LIMIT :limit
    """)
    suspend fun searchForHub(query: String, limit: Int): List<PlaceEntity>

    @Query("SELECT * FROM places WHERE archived = 0 ORDER BY updated_at DESC, nickname COLLATE NOCASE ASC")
    fun listPlacesBlocking(): List<PlaceEntity>

    @Query("SELECT * FROM places ORDER BY archived ASC, updated_at DESC, nickname COLLATE NOCASE ASC")
    fun listAllPlacesBlocking(): List<PlaceEntity>

    @Query("SELECT * FROM places ORDER BY uuid ASC")
    suspend fun listAllPlacesForBackup(): List<PlaceEntity>

    @Query("SELECT * FROM places WHERE uuid = :uuid LIMIT 1")
    suspend fun getPlace(uuid: String): PlaceEntity?

    @Query("SELECT * FROM places WHERE uuid = :uuid LIMIT 1")
    fun getPlaceBlocking(uuid: String): PlaceEntity?

    @Query("UPDATE places SET first_check_in_at_place = :timestamp WHERE uuid = :uuid AND first_check_in_at_place IS NULL")
    suspend fun setPlaceFirstCheckInAtIfMissing(uuid: String, timestamp: Long): Int

    @Query("UPDATE places SET first_check_in_at_place = :timestamp WHERE uuid = :uuid AND first_check_in_at_place IS NULL")
    fun setPlaceFirstCheckInAtIfMissingBlocking(uuid: String, timestamp: Long): Int

    @Query(
        """
        SELECT * FROM places
        WHERE archived = 0
          AND lat IS NOT NULL AND lon IS NOT NULL
          AND ((lat - :lat) * (lat - :lat) + (lon - :lon) * (lon - :lon)) <= (:degreeRadius * :degreeRadius)
        ORDER BY updated_at DESC
        """,
    )
    fun nearbyBlocking(lat: Double, lon: Double, degreeRadius: Double): List<PlaceEntity>

    @Query("SELECT * FROM places WHERE uuid IN (:uuids)")
    fun placesByUuidsBlocking(uuids: List<String>): List<PlaceEntity>

    @Query("SELECT * FROM places WHERE uuid IN (:uuids)")
    suspend fun placesByUuids(uuids: List<String>): List<PlaceEntity>

    @Query(
        """
        SELECT * FROM places
        WHERE archived = 0
          AND lat IS NOT NULL AND lon IS NOT NULL
          AND lat BETWEEN :minLat AND :maxLat
          AND (
              (:minLon <= :maxLon AND lon BETWEEN :minLon AND :maxLon)
              OR (:minLon > :maxLon AND (lon >= :minLon OR lon <= :maxLon))
          )
        ORDER BY nickname COLLATE NOCASE ASC, updated_at DESC
        LIMIT :limit
        """,
    )
    fun placesInBoundingBoxBlocking(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int,
    ): List<PlaceEntity>

    @Query(
        """
        SELECT * FROM places
        WHERE archived = 0
          AND lat IS NOT NULL AND lon IS NOT NULL
        ORDER BY nickname COLLATE NOCASE ASC, updated_at DESC
        LIMIT :limit
        """,
    )
    fun placesWithCoordinatesBlocking(limit: Int): List<PlaceEntity>

    /** Stable, bounded pages; avoids dropping near matches when an archive exceeds 20k places. */
    @Query(
        """
        SELECT * FROM places
        WHERE archived = 0
          AND lat BETWEEN :minLat AND :maxLat
          AND (
              (:minLon <= :maxLon AND lon BETWEEN :minLon AND :maxLon)
              OR (:minLon > :maxLon AND (lon >= :minLon OR lon <= :maxLon))
          )
        ORDER BY nickname COLLATE NOCASE ASC, updated_at DESC, uuid ASC
        LIMIT :limit OFFSET :offset
        """,
    )
    fun placesInBoundingBoxPageBlocking(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limit: Int, offset: Int,
    ): List<PlaceEntity>

    @Query(
        """
        SELECT * FROM places
        WHERE archived = 0 AND lat BETWEEN -90 AND 90 AND lon BETWEEN -180 AND 180
        ORDER BY nickname COLLATE NOCASE ASC, updated_at DESC, uuid ASC
        LIMIT :limit OFFSET :offset
        """,
    )
    fun placesWithCoordinatesPageBlocking(limit: Int, offset: Int): List<PlaceEntity>

    @Query("SELECT * FROM places WHERE archived=0 AND lat IS NOT NULL AND lon IS NOT NULL ORDER BY updated_at DESC,uuid ASC LIMIT :limit")
    suspend fun placesWithCoordinates(limit: Int): List<PlaceEntity>

    @Query("SELECT * FROM place_geo_metadata ORDER BY place_uuid")
    fun observeGeoMetadata(): Flow<List<PlaceGeoMetadataEntity>>

    @Query("SELECT * FROM place_geo_metadata WHERE place_uuid IN (:ids) AND source = 'OpenStreetMap / Fødevarestyrelsen'")
    suspend fun catalogSnapshots(ids: List<String>): List<PlaceGeoMetadataEntity>

    @Query("SELECT raw_json FROM place_geo_metadata WHERE source = 'OpenStreetMap / Fødevarestyrelsen'")
    suspend fun publicPlaceSnapshots(): List<String>

    @Query("""
        SELECT places.* FROM places
        LEFT JOIN place_geo_metadata ON place_geo_metadata.place_uuid = places.uuid
        WHERE places.archived = 0 AND places.lat BETWEEN -90 AND 90 AND places.lon BETWEEN -180 AND 180
          AND (place_geo_metadata.place_uuid IS NULL
            OR place_geo_metadata.latitude_snapshot != places.lat
            OR place_geo_metadata.longitude_snapshot != places.lon)
        ORDER BY places.created_at ASC LIMIT :limit
    """)
    suspend fun placesNeedingGeoMetadata(limit: Int): List<PlaceEntity>

    @Upsert
    suspend fun upsertGeoMetadata(metadata: PlaceGeoMetadataEntity)

    @Upsert
    suspend fun upsertPlace(place: PlaceEntity)

    @Upsert
    fun upsertPlaceBlocking(place: PlaceEntity)

    @Delete
    suspend fun deletePlace(place: PlaceEntity)

    @Query("DELETE FROM places WHERE uuid = :uuid")
    suspend fun deletePlaceByUuid(uuid: String): Int

    @Query("UPDATE places SET archived = :archived, updated_at = :updatedAt WHERE uuid = :uuid")
    suspend fun setPlaceArchived(uuid: String, archived: Boolean, updatedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAlias(alias: PlaceAliasEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAliasBlocking(alias: PlaceAliasEntity): Long

    @Query("SELECT * FROM place_aliases ORDER BY updated_at DESC, alias COLLATE NOCASE")
    fun listAliasesBlocking(): List<PlaceAliasEntity>

    @Query("SELECT * FROM place_aliases WHERE app_scope IS NULL OR app_scope = 'Google Timeline' ORDER BY id ASC")
    fun observeCanonicalPlaceAliases(): Flow<List<PlaceAliasEntity>>

    @Query("SELECT * FROM place_aliases ORDER BY id ASC")
    suspend fun listAliasesForBackup(): List<PlaceAliasEntity>

    @Query("SELECT * FROM place_aliases WHERE id = :id LIMIT 1")
    fun getAliasBlocking(id: Long): PlaceAliasEntity?

    @Query("SELECT * FROM place_aliases WHERE place_uuid = :placeUuid ORDER BY alias COLLATE NOCASE")
    suspend fun aliasesForPlace(placeUuid: String): List<PlaceAliasEntity>

    @Query("DELETE FROM place_aliases WHERE id = :id")
    fun deleteAliasByIdBlocking(id: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLink(link: PlaceLinkEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertLinkBlocking(link: PlaceLinkEntity): Long

    @Query("SELECT * FROM place_links ORDER BY updated_at DESC")
    fun listLinksBlocking(): List<PlaceLinkEntity>

    @Query("SELECT * FROM place_links ORDER BY id ASC")
    suspend fun listLinksForBackup(): List<PlaceLinkEntity>

    @Query("SELECT * FROM place_links WHERE id = :id LIMIT 1")
    fun getLinkBlocking(id: Long): PlaceLinkEntity?

    @Query("SELECT * FROM place_links WHERE place_uuid = :placeUuid ORDER BY updated_at DESC")
    suspend fun linksForPlace(placeUuid: String): List<PlaceLinkEntity>

    @Query("SELECT * FROM place_links WHERE owner_app = :ownerApp AND owner_type = :ownerType AND owner_id = :ownerId ORDER BY id ASC")
    suspend fun linksForOwner(ownerApp: String, ownerType: String, ownerId: String): List<PlaceLinkEntity>

    @Query("DELETE FROM place_links WHERE id = :id")
    fun deleteLinkByIdBlocking(id: Long): Int

    @Query("SELECT COUNT(*) FROM places")
    fun countPlacesBlocking(): Int

    @Query("SELECT COUNT(*) FROM place_aliases")
    fun countAliasesBlocking(): Int

    @Query("SELECT COUNT(*) FROM place_links")
    fun countLinksBlocking(): Int

    @Query(
        """
        SELECT * FROM route_distance_cache
        WHERE origin_place_id = :originPlaceId
          AND destination_place_id = :destinationPlaceId
          AND travel_mode = :travelMode
          AND provider = :provider
        LIMIT 1
        """
    )
    suspend fun getRouteDistanceCache(
        originPlaceId: String,
        destinationPlaceId: String,
        travelMode: String,
        provider: String,
    ): RouteDistanceCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRouteDistanceCache(cache: RouteDistanceCacheEntity): Long

    @Query("SELECT COUNT(*) FROM route_distance_cache")
    fun countRouteDistanceCacheBlocking(): Int

    @Query("SELECT * FROM route_distance_cache ORDER BY id ASC")
    suspend fun listRouteDistanceCacheForBackup(): List<RouteDistanceCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: PlaceEventEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEventBlocking(event: PlaceEventEntity): Long

    @Update
    suspend fun updateEvent(event: PlaceEventEntity): Int

    @Transaction
    suspend fun insertEventAndInitializeStats(event: PlaceEventEntity): Long {
        val id = insertEvent(event)
        recalculateStatsBaselines()
        return id
    }

    @Transaction
    fun insertEventAndInitializeStatsBlocking(event: PlaceEventEntity): Long {
        val id = insertEventBlocking(event)
        recalculateStatsBaselinesBlocking()
        return id
    }

    @Query("SELECT * FROM place_events ORDER BY timestamp DESC, id DESC")
    fun observeEvents(): Flow<List<PlaceEventEntity>>

    @Query("SELECT * FROM place_events ORDER BY timestamp DESC, id DESC")
    suspend fun listEvents(): List<PlaceEventEntity>

    @Query("SELECT * FROM place_events ORDER BY timestamp DESC, id DESC")
    fun listEventsBlocking(): List<PlaceEventEntity>

    @Query("SELECT * FROM place_events ORDER BY id ASC")
    suspend fun listEventsForBackup(): List<PlaceEventEntity>

    @Query("SELECT * FROM place_events WHERE id = :id LIMIT 1")
    fun getEventBlocking(id: Long): PlaceEventEntity?

    @Query("SELECT * FROM place_events WHERE id = :id LIMIT 1")
    suspend fun getEvent(id: Long): PlaceEventEntity?

    @Query("SELECT * FROM place_events WHERE event_uuid = :eventUuid LIMIT 1")
    suspend fun getEventByUuid(eventUuid: String): PlaceEventEntity?

    @Query("SELECT * FROM place_events WHERE session_uuid = :sessionUuid ORDER BY timestamp ASC, id ASC")
    suspend fun eventsForSession(sessionUuid: String): List<PlaceEventEntity>

    @Upsert
    suspend fun upsertCheckInAttempt(attempt: CheckInAttemptEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCheckInAttemptCandidates(candidates: List<CheckInAttemptCandidateEntity>)

    @Query("DELETE FROM check_in_attempt_candidates WHERE attempt_id = :attemptId")
    suspend fun deleteCheckInAttemptCandidates(attemptId: String): Int

    @Query("SELECT * FROM check_in_attempts WHERE outcome = 'IN_PROGRESS' ORDER BY started_at ASC")
    suspend fun inProgressCheckInAttempts(): List<CheckInAttemptEntity>

    @Query("SELECT COUNT(*) FROM check_in_attempts WHERE outcome = :outcome")
    suspend fun countCheckInAttemptsByOutcome(outcome: String): Int

    @Query("SELECT COUNT(*) FROM check_in_attempt_candidates WHERE attempt_id = :attemptId")
    suspend fun countCheckInAttemptCandidates(attemptId: String): Int

    @Query("SELECT * FROM check_in_attempts WHERE id = :attemptId LIMIT 1")
    suspend fun checkInAttempt(attemptId: String): CheckInAttemptEntity?

    @Query("""
        SELECT a.*, COALESCE(NULLIF(p.nickname, ''), p.address) AS place_name
        FROM check_in_attempts a
        LEFT JOIN places p ON p.uuid = COALESCE(a.selected_place_id, a.matched_place_id)
        ORDER BY a.started_at DESC, a.id DESC
        LIMIT :limit
    """)
    fun observeRecentCheckInAttempts(limit: Int): Flow<List<CheckInAttemptWithPlaceName>>

    @Transaction
    @Query("""
        SELECT a.*, COALESCE(NULLIF(p.nickname, ''), p.address) AS place_name
        FROM check_in_attempts a
        LEFT JOIN places p ON p.uuid = COALESCE(a.selected_place_id, a.matched_place_id)
        ORDER BY a.started_at DESC, a.id DESC
        LIMIT :limit
    """)
    fun observeRecentCheckInAttemptDiagnostics(limit: Int): Flow<List<CheckInAttemptDiagnostic>>

    @Query("""
        SELECT * FROM check_in_attempt_candidates
        WHERE attempt_id = :attemptId
        ORDER BY rank ASC, distance_m ASC
    """)
    suspend fun checkInAttemptCandidates(attemptId: String): List<CheckInAttemptCandidateEntity>

    @Query("""
        SELECT e.session_uuid AS stable_id,e.place_id AS place_id,
               COALESCE(NULLIF(p.nickname,''),p.address,'Place') AS place_name,
               MIN(CASE WHEN e.event_type='CHECK_IN' THEN e.timestamp END) AS start_ms,
               MIN(CASE WHEN e.event_type='CHECK_OUT' THEN e.timestamp END) AS end_ms
        FROM place_events e JOIN places p ON p.uuid=e.place_id
        WHERE e.session_uuid != ''
        GROUP BY e.session_uuid,e.place_id
        HAVING start_ms IS NOT NULL AND start_ms < :toMs AND (end_ms IS NULL OR end_ms > :fromMs)
        ORDER BY start_ms DESC,stable_id DESC LIMIT :limit OFFSET :offset
    """)
    suspend fun temporalVisits(fromMs: Long, toMs: Long, limit: Int, offset: Int): List<PlaceVisitHubRow>

    @Query("DELETE FROM place_events WHERE event_uuid = :eventUuid")
    suspend fun deleteEventByUuid(eventUuid: String): Int

    @Query("DELETE FROM place_events WHERE session_uuid = :sessionUuid")
    suspend fun deleteEventsBySessionUuid(sessionUuid: String): Int

    @Query(
        """
        WITH latest_open_session AS (
            SELECT checkins.* FROM place_events AS checkins
            WHERE checkins.event_type = 'CHECK_IN'
              AND TRIM(checkins.session_uuid, CHAR(9, 10, 11, 12, 13, 32)) <> ''
              AND NOT EXISTS (
                SELECT 1 FROM place_events AS checkouts
                WHERE checkouts.session_uuid = checkins.session_uuid
                  AND checkouts.event_type = 'CHECK_OUT'
              )
              AND NOT EXISTS (
                SELECT 1 FROM place_events AS earlier
                WHERE earlier.session_uuid = checkins.session_uuid
                  AND earlier.event_type = 'CHECK_IN'
                  AND (earlier.timestamp < checkins.timestamp OR
                       (earlier.timestamp = checkins.timestamp AND earlier.id < checkins.id))
              )
            ORDER BY checkins.timestamp DESC, checkins.session_uuid DESC
            LIMIT 1
        )
        SELECT * FROM latest_open_session
        UNION ALL
        SELECT * FROM place_events
        WHERE event_type IN ('CHECK_IN', 'CHECK_OUT')
          AND TRIM(session_uuid, CHAR(9, 10, 11, 12, 13, 32)) = ''
        """
    )
    suspend fun listActiveVisitCandidates(): List<PlaceEventEntity>

    @Query("SELECT COUNT(*) FROM place_events")
    fun countEventsBlocking(): Int

    @Query("SELECT COUNT(*) FROM history_audit_log")
    fun countHistoryAuditLogBlocking(): Int

    @Query("SELECT COUNT(*) FROM history_actions")
    fun countHistoryActionsBlocking(): Int

    @Query("SELECT * FROM global_stats_state WHERE id = 1 LIMIT 1")
    fun observeGlobalStatsState(): Flow<GlobalStatsStateEntity?>

    @Query("SELECT * FROM global_stats_state WHERE id = 1 LIMIT 1")
    fun getGlobalStatsStateBlocking(): GlobalStatsStateEntity?

    @Query("SELECT * FROM global_stats_state ORDER BY id ASC")
    suspend fun listGlobalStatsForBackup(): List<GlobalStatsStateEntity>

    @Query("SELECT * FROM history_audit_log ORDER BY id ASC")
    suspend fun listHistoryAuditLogForBackup(): List<HistoryAuditLogEntity>

    @Query("SELECT * FROM history_actions ORDER BY id ASC")
    suspend fun listHistoryActionsForBackup(): List<HistoryActionEntity>

    @Query("SELECT * FROM place_geofence_configs ORDER BY id ASC")
    suspend fun listGeofenceConfigsForBackup(): List<PlaceGeofenceConfigEntity>

    @Query("SELECT * FROM place_geofence_transition_log ORDER BY id ASC")
    suspend fun listGeofenceTransitionLogForBackup(): List<PlaceGeofenceTransitionLogEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restorePlaces(rows: List<PlaceEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreAliases(rows: List<PlaceAliasEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreLinks(rows: List<PlaceLinkEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreEvents(rows: List<PlaceEventEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreGlobalStats(rows: List<GlobalStatsStateEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreRouteDistanceCache(rows: List<RouteDistanceCacheEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreHistoryAuditLog(rows: List<HistoryAuditLogEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreHistoryActions(rows: List<HistoryActionEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreGeofenceConfigs(rows: List<PlaceGeofenceConfigEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun restoreGeofenceTransitionLog(rows: List<PlaceGeofenceTransitionLogEntity>)

    @Query("DELETE FROM route_distance_cache")
    suspend fun clearRouteDistanceCacheForRestore()

    @Query("DELETE FROM place_aliases")
    suspend fun clearAliasesForRestore()

    @Query("DELETE FROM place_links")
    suspend fun clearLinksForRestore()

    @Query("SELECT * FROM place_geofence_configs ORDER BY place_uuid ASC")
    fun observeGeofenceConfigs(): Flow<List<PlaceGeofenceConfigEntity>>

    @Query("SELECT * FROM place_geofence_configs WHERE place_uuid = :placeUuid LIMIT 1")
    suspend fun geofenceConfig(placeUuid: String): PlaceGeofenceConfigEntity?

    @Query(ACTIVE_RULES + " AND c.place_uuid = :placeUuid")
    suspend fun activeGeofenceConfig(placeUuid: String): PlaceGeofenceConfigEntity?

    @Query(ACTIVE_RULES + " ORDER BY c.updated_at DESC")
    suspend fun enabledGeofenceConfigs(): List<PlaceGeofenceConfigEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGeofenceConfig(config: PlaceGeofenceConfigEntity): Long

    @Query("""
        INSERT OR IGNORE INTO place_geofence_configs
            (place_uuid, enabled, enter_enabled, exit_enabled, enter_action, exit_action, created_at, updated_at)
        SELECT uuid, CASE WHEN EXISTS (
            SELECT 1 FROM place_geofence_transition_log
            WHERE place_geofence_transition_log.place_uuid = places.uuid
              AND transition = 'USER_OPT_OUT' AND bucket = 0
        ) THEN 0 ELSE 1 END, 1, 1, 'NOTIFY', 'NOTIFY', :now, :now FROM places
        WHERE archived = 0 AND (:onlyUuid IS NULL OR uuid = :onlyUuid) AND NOT EXISTS (
            SELECT 1 FROM place_geofence_configs WHERE place_uuid = places.uuid
        )
    """)
    suspend fun insertMissingGeofenceDefaults(now: Long, onlyUuid: String? = null)

    @Query("""
        UPDATE place_geofence_configs SET enabled = 1, updated_at = :now
        WHERE enabled = 0 AND EXISTS (
            SELECT 1 FROM places WHERE uuid = place_uuid AND archived = 0
        ) AND NOT EXISTS (
            SELECT 1 FROM hub_preferences WHERE namespace = 'places.collection.v1:' || place_geofence_configs.place_uuid
        ) AND NOT EXISTS (
            SELECT 1 FROM place_geofence_transition_log
            WHERE place_geofence_transition_log.place_uuid = place_geofence_configs.place_uuid
              AND transition = 'USER_OPT_OUT' AND bucket = 0
        )
    """)
    suspend fun activateLegacyGeofenceDefaults(now: Long)

    @Transaction
    suspend fun restoreGeofenceDefaults(now: Long) {
        insertMissingGeofenceDefaults(now)
        activateLegacyGeofenceDefaults(now)
    }

    @Query("DELETE FROM place_geofence_transition_log WHERE place_uuid = :placeUuid AND transition = 'USER_OPT_OUT' AND bucket = 0")
    suspend fun clearGeofenceOptOut(placeUuid: String): Int

    @Query("DELETE FROM place_geofence_configs WHERE place_uuid = :placeUuid")
    suspend fun deleteGeofenceConfig(placeUuid: String): Int

    @Query("SELECT * FROM place_geofence_transition_log WHERE transition IN ('CHECK_IN_PENDING', 'CHECK_OUT_PENDING', 'SWITCH_PENDING') ORDER BY id DESC LIMIT 1")
    suspend fun pendingGeofencePrompt(): PlaceGeofenceTransitionLogEntity?

    @Query("""
        SELECT EXISTS(SELECT 1 FROM place_geofence_transition_log
        WHERE place_uuid = :placeUuid AND transition = 'CHECK_OUT_PENDING' AND bucket >= -:detectedAt)
    """)
    suspend fun hasPendingGeofenceCheckoutAtOrBefore(placeUuid: String, detectedAt: Long): Boolean

    @Query("UPDATE place_geofence_transition_log SET transition = :status, created_at = :resolvedAt WHERE id = :id AND transition IN ('CHECK_IN_PENDING', 'CHECK_OUT_PENDING', 'SWITCH_PENDING')")
    suspend fun resolveGeofencePrompt(id: Long, status: String, resolvedAt: Long): Int

    @Query("SELECT MAX(created_at) FROM place_geofence_transition_log WHERE transition = :status")
    suspend fun lastGeofenceDecision(status: String): Long?

    @Query("SELECT MAX(created_at) FROM place_geofence_transition_log WHERE place_uuid = :placeUuid AND transition = :status")
    suspend fun lastGeofenceDecisionForPlace(placeUuid: String, status: String): Long?

    @Query("SELECT transition FROM place_geofence_transition_log WHERE place_uuid = :place AND transition IN ('ENTER','EXIT','DWELL') ORDER BY created_at DESC, id DESC LIMIT 1")
    suspend fun lastGeofenceSignal(place: String): String?

    @Query("SELECT MAX(timestamp) FROM place_events WHERE event_type IN ('CHECK_IN','CHECK_OUT')")
    suspend fun latestVisitTime(): Long?

    @Query("DELETE FROM place_geofence_transition_log WHERE id = :id")
    suspend fun deleteGeofenceTransitionLog(id: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertGeofenceTransitionLog(log: PlaceGeofenceTransitionLogEntity): Long

    @Query("UPDATE place_geofence_configs SET last_enter_at = :timestamp, updated_at = :timestamp WHERE place_uuid = :placeUuid")
    suspend fun markGeofenceEnter(placeUuid: String, timestamp: Long): Int

    @Query("UPDATE place_geofence_configs SET last_exit_at = :timestamp, updated_at = :timestamp WHERE place_uuid = :placeUuid")
    suspend fun markGeofenceExit(placeUuid: String, timestamp: Long): Int

    @Query("DELETE FROM place_events")
    suspend fun clearEventsForRestore()

    @Query("DELETE FROM global_stats_state")
    suspend fun clearGlobalStatsForRestore()

    @Query("DELETE FROM history_audit_log")
    suspend fun clearHistoryAuditLogForRestore()

    @Query("DELETE FROM history_actions")
    suspend fun clearHistoryActionsForRestore()

    @Query("DELETE FROM place_geofence_configs")
    suspend fun clearGeofenceConfigsForRestore()

    @Query("DELETE FROM place_geofence_transition_log")
    suspend fun clearGeofenceTransitionLogForRestore()

    @Query("DELETE FROM places")
    suspend fun clearPlacesForRestore()

    @Transaction
    suspend fun readSnapshot(): LuoghiSnapshot = LuoghiSnapshot(
        places = listAllPlacesForBackup(),
        aliases = listAliasesForBackup(),
        links = listLinksForBackup(),
        events = listEventsForBackup(),
        globalStats = listGlobalStatsForBackup(),
        routeDistanceCache = listRouteDistanceCacheForBackup(),
        historyAuditLog = listHistoryAuditLogForBackup(),
        historyActions = listHistoryActionsForBackup(),
        geofenceConfigs = listGeofenceConfigsForBackup(),
        geofenceTransitionLog = listGeofenceTransitionLogForBackup(),
    )

    @Transaction
    suspend fun replaceSnapshot(snapshot: LuoghiSnapshot) {
        clearRouteDistanceCacheForRestore()
        clearAliasesForRestore()
        clearLinksForRestore()
        clearEventsForRestore()
        clearGlobalStatsForRestore()
        clearHistoryAuditLogForRestore()
        clearHistoryActionsForRestore()
        clearGeofenceTransitionLogForRestore()
        clearGeofenceConfigsForRestore()
        clearPlacesForRestore()

        restorePlaces(snapshot.places)
        restoreGlobalStats(snapshot.globalStats)
        restoreEvents(snapshot.events)
        restoreAliases(snapshot.aliases)
        restoreLinks(snapshot.links)
        restoreRouteDistanceCache(snapshot.routeDistanceCache)
        restoreHistoryAuditLog(snapshot.historyAuditLog)
        restoreHistoryActions(snapshot.historyActions)
        restoreGeofenceConfigs(snapshot.geofenceConfigs)
        restoreGeofenceTransitionLog(snapshot.geofenceTransitionLog)
    }

    @Query("INSERT OR IGNORE INTO global_stats_state(id, first_check_in_at_global) VALUES(1, :timestamp)")
    suspend fun insertGlobalFirstCheckInAtIfMissing(timestamp: Long)

    @Query("INSERT OR IGNORE INTO global_stats_state(id, first_check_in_at_global) VALUES(1, :timestamp)")
    fun insertGlobalFirstCheckInAtIfMissingBlocking(timestamp: Long)

    @Query(
        """
        UPDATE places
        SET first_check_in_at_place = (
            SELECT MIN(timestamp)
            FROM place_events
            WHERE place_events.place_id = places.uuid
              AND place_events.event_type = 'CHECK_IN'
        )
        """
    )
    suspend fun refreshPlaceFirstCheckInBaselines()

    @Query(
        """
        UPDATE places
        SET first_check_in_at_place = (
            SELECT MIN(timestamp)
            FROM place_events
            WHERE place_events.place_id = places.uuid
              AND place_events.event_type = 'CHECK_IN'
        )
        """
    )
    fun refreshPlaceFirstCheckInBaselinesBlocking()

    @Query("DELETE FROM global_stats_state")
    suspend fun clearGlobalStatsState()

    @Query("DELETE FROM global_stats_state")
    fun clearGlobalStatsStateBlocking()

    @Query(
        """
        INSERT INTO global_stats_state(id, first_check_in_at_global)
        SELECT 1, first_check_in_at_global
        FROM (
            SELECT MIN(timestamp) AS first_check_in_at_global
            FROM place_events
            WHERE event_type = 'CHECK_IN'
        )
        WHERE first_check_in_at_global IS NOT NULL
        """
    )
    suspend fun rebuildGlobalStatsState()

    @Query(
        """
        INSERT INTO global_stats_state(id, first_check_in_at_global)
        SELECT 1, first_check_in_at_global
        FROM (
            SELECT MIN(timestamp) AS first_check_in_at_global
            FROM place_events
            WHERE event_type = 'CHECK_IN'
        )
        WHERE first_check_in_at_global IS NOT NULL
        """
    )
    fun rebuildGlobalStatsStateBlocking()

    @Transaction
    suspend fun recalculateStatsBaselines() {
        refreshPlaceFirstCheckInBaselines()
        clearGlobalStatsState()
        rebuildGlobalStatsState()
    }

    @Transaction
    fun recalculateStatsBaselinesBlocking() {
        refreshPlaceFirstCheckInBaselinesBlocking()
        clearGlobalStatsStateBlocking()
        rebuildGlobalStatsStateBlocking()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistoryAction(action: HistoryActionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAuditLog(entry: HistoryAuditLogEntity): Long

    @Query("SELECT * FROM history_actions WHERE status = 'APPLIED' ORDER BY created_at DESC, id DESC LIMIT 1")
    fun observeLatestUndoableAction(): Flow<HistoryActionEntity?>

    @Query("SELECT * FROM history_actions WHERE status = 'UNDONE' ORDER BY updated_at DESC, id DESC LIMIT 1")
    fun observeLatestRedoableAction(): Flow<HistoryActionEntity?>

    @Query("SELECT * FROM history_actions WHERE status = 'APPLIED' ORDER BY created_at DESC, id DESC LIMIT 1")
    suspend fun latestUndoableAction(): HistoryActionEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM history_actions WHERE entity_id = :eventUuid AND source = :source AND action_type = 'EVENT_DELETE')")
    suspend fun hasGeofenceCorrectionAction(eventUuid: String, source: String): Boolean

    @Query("SELECT * FROM history_actions WHERE status = 'UNDONE' ORDER BY updated_at DESC, id DESC LIMIT 1")
    suspend fun latestRedoableAction(): HistoryActionEntity?

    @Query("UPDATE history_actions SET status = :status, updated_at = :updatedAt WHERE action_uuid = :actionUuid")
    suspend fun updateHistoryActionStatus(actionUuid: String, status: String, updatedAt: Long): Int

    // Places tags live in their own namespace; they never resolve against Timer tags.
    @Query("SELECT * FROM place_tags ORDER BY name COLLATE NOCASE ASC, id ASC")
    fun observePlaceTags(): Flow<List<PlaceTagEntity>>

    @Query("SELECT * FROM place_tags ORDER BY name COLLATE NOCASE ASC, id ASC")
    suspend fun listPlaceTags(): List<PlaceTagEntity>

    @Query("SELECT * FROM place_tags WHERE normalized_name = :normalizedName LIMIT 1")
    suspend fun getPlaceTagByNormalizedName(normalizedName: String): PlaceTagEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlaceTag(tag: PlaceTagEntity): Long

    @Query("""
        SELECT t.* FROM place_tags t
        INNER JOIN place_tag_cross_ref x ON x.tag_id = t.id
        WHERE x.place_uuid = :placeUuid
        ORDER BY t.name COLLATE NOCASE ASC, t.id ASC
    """)
    suspend fun tagsForPlace(placeUuid: String): List<PlaceTagEntity>

    @Query("""
        SELECT t.id FROM place_tags t
        INNER JOIN place_tag_cross_ref x ON x.tag_id = t.id
        WHERE x.place_uuid = :placeUuid
        ORDER BY t.id ASC
    """)
    suspend fun tagIdsForPlace(placeUuid: String): List<Long>

    @Query("SELECT * FROM place_tag_cross_ref ORDER BY place_uuid ASC, tag_id ASC")
    suspend fun listPlaceTagCrossRefsForBackup(): List<PlaceTagCrossRef>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlaceTagCrossRefs(refs: List<PlaceTagCrossRef>)

    @Query("DELETE FROM place_tag_cross_ref WHERE place_uuid = :placeUuid")
    suspend fun clearPlaceTagCrossRefs(placeUuid: String): Int

}
