package com.supercontacts.app.data.local

import androidx.room.ColumnInfo

data class ContactStatsRow(
    @ColumnInfo(name = "last_modified_at") val lastModifiedAt: Long?,
    @ColumnInfo(name = "last_opened_at") val lastOpenedAt: Long?,
    @ColumnInfo(name = "last_self_initiative_at") val lastSelfInitiativeAt: Long?,
    @ColumnInfo(name = "last_other_initiative_at") val lastOtherInitiativeAt: Long?,
    @ColumnInfo(name = "open_count") val openCount: Int,
    @ColumnInfo(name = "known_since_at") val knownSinceAt: Long?,
)
