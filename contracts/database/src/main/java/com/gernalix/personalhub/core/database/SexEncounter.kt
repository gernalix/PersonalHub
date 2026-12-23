package com.gernalix.personalhub.core.database

import androidx.room.*
import com.gernalix.luoghi.data.PlaceEntity
import com.supercontacts.app.data.local.ContactEntity

/** Completed records only. A null answer is distinct from an explicit false. */
@Entity(
    tableName = "sex_encounters",
    foreignKeys = [
        ForeignKey(entity = ContactEntity::class, parentColumns = ["public_id"], childColumns = ["partner_id"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = PlaceEntity::class, parentColumns = ["uuid"], childColumns = ["luogo_id"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("partner_id"), Index("luogo_id"), Index("timer_session_id"), Index("inizio")],
)
data class SexEncounter(
    @PrimaryKey val id: String,
    val inizio: Long,
    val fine: Long?,
    val partner_id: String?,
    val luogo_id: String?,
    val timer_session_id: String?,
    val sesh_id: String?,
    val orgia_id: String?,
    val cruising_id: String?,
    val anale: Boolean,
    val orale: Boolean,
    val masturbazione: Boolean,
    val gruppo: Boolean,
    val cruising: Boolean,
    val sostanze: Boolean,
    val eiaculazione: Boolean,
    val droghe_offerte: Boolean?,
    val overdose: Boolean?,
    val mia_iniz: Boolean?,
    val gli_piacque: Boolean?,
    val voto: Int?,
    val video: String?,
    val audio: String?,
    val lui_succhia: Boolean?,
    val io_scopo: Boolean?,
    val io_succhio: Boolean?,
    val lui_scopa: Boolean?,
    val bb: Boolean?,
    val record: Boolean?,
    val lube: Boolean?,
    val workflowy: String?,
    val libido: Boolean?,
    val dom: Boolean?,
    val dolore: Boolean?,
    val dove_sborra: String?,
    val chiacchiere: Boolean?,
    val kink: Boolean?,
    val viene_sega: Boolean?,
    val notes: String?,
    val created_at: Long,
    val updated_at: Long,
)

@Dao
interface SexEncounterDao {
    @Query("SELECT * FROM sex_encounters ORDER BY inizio DESC, id DESC")
    fun list(): List<SexEncounter>

    @Query("SELECT * FROM sex_encounters WHERE id=:id")
    fun byId(id: String): SexEncounter?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(value: SexEncounter)

    @Update
    fun update(value: SexEncounter): Int

    @Query("DELETE FROM sex_encounters WHERE id=:id")
    fun delete(id: String): Int
}
