package com.wordpulse.app.data

import androidx.room.ColumnInfo

/** Word fields used by archive search and linguistic analysis. */
data class WordArchiveRow(
    @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "original_word") val originalWord: String,
    @ColumnInfo(name = "normalized_word") val normalizedWord: String,
    @ColumnInfo(name = "created_at_utc_ms") val createdAtUtcMs: Long,
    @ColumnInfo(name = "session_id") val sessionId: String,
)
