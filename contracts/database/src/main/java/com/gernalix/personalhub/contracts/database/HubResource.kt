package com.gernalix.personalhub.contracts.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

object HubResourceKinds {
    const val WEB_URL = "web_url"
    const val ANDROID_URI = "android_uri"
    const val NOTE = "note"
    const val SAF_DOCUMENT = "saf_document"
}

@Entity(tableName = "hub_resources")
data class HubResource(
    @PrimaryKey val id: String,
    val kind: String,
    val title: String?,
    val value: String,
    val persistedPermission: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

@Dao
interface HubResourceDao {
    @Query("SELECT * FROM hub_resources WHERE id=:id") suspend fun resource(id: String): HubResource?
    @Query("SELECT * FROM hub_resources WHERE id IN (:ids)") suspend fun resources(ids: List<String>): List<HubResource>
    @Query("""
        SELECT * FROM hub_resources
        WHERE (:query = '' OR instr(lower(title), lower(:query)) > 0 OR instr(lower(value), lower(:query)) > 0)
          AND (:beforeUpdatedAt IS NULL OR updatedAt < :beforeUpdatedAt OR (updatedAt = :beforeUpdatedAt AND id > :afterId))
        ORDER BY updatedAt DESC, id ASC
        LIMIT :limit
    """)
    suspend fun searchResourcePage(query: String, beforeUpdatedAt: Long?, afterId: String?, limit: Int): List<HubResource>
    @Insert suspend fun insert(resource: HubResource)
    @Update suspend fun update(resource: HubResource)
    @Query("DELETE FROM hub_resources WHERE id=:id") suspend fun delete(id: String)
}
