package com.gernalix.common.storage

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID

/** One product supplies its own additional DDL and domain checks. No global entity registry. */
interface ProductSchema {
    val version: Int
    fun create(database: SQLiteDatabase)
    fun validate(database: SQLiteDatabase)

    object SettingsOnly : ProductSchema {
        override val version = 1
        override fun create(database: SQLiteDatabase) = Unit
        override fun validate(database: SQLiteDatabase) = Unit
    }
}

data class Profile(val id: String, val name: String) {
    init { require(isId(id) && name == name.trim() && validName(name)) }

    companion object {
        const val MAX_NAME = 80
        fun validName(name: String) = name.isNotBlank() && name.length <= MAX_NAME &&
            name.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }

        internal fun isId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        internal fun create(name: String) = Profile(UUID.randomUUID().toString(), name.trim())
    }
}

data class ProfileList(val active: Profile, val all: List<Profile>, val canUndoReplacement: Boolean)
data class HistoryEvent(val id: String, val timestampMs: Long, val description: String)
data class Capture(val active: String, val revision: String, val files: List<File>)
data class SnapshotInfo(val profile: Profile, val generation: Long)

internal fun List<Profile>.requireValid(active: String) {
    require(isNotEmpty() && size <= ProfileStore.MAX_PROFILES && any { it.id == active })
    require(distinctBy { it.id }.size == size && distinctBy { it.name.lowercase() }.size == size)
}
