package com.supercontacts.app.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** A null owner means the field is available to every present and future contact. */
@Entity(
    tableName = "contact_custom_field_definitions",
    foreignKeys = [ForeignKey(
        entity = ContactEntity::class,
        parentColumns = ["id"],
        childColumns = ["owner_contact_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["owner_contact_id"])],
)
data class ContactCustomFieldDefinitionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "owner_contact_id") val ownerContactId: Long?,
    val title: String,
    val kind: String,
    val position: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
