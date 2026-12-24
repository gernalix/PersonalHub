package com.gernalix.personalhub.workflowysync

import android.content.SharedPreferences
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class WorkflowySyncOutcome { SUCCESS, ERROR }

internal data class WorkflowyExportStatus(
    val latestOutcome: WorkflowySyncOutcome? = null,
    val lastAttemptAt: Long? = null,
    val lastSuccessAt: Long? = null,
    val lastSuccessEntries: Int? = null,
    val lastErrorAt: Long? = null,
    val lastErrorMessage: String? = null,
    val syncing: Boolean = false,
    val completedEntries: Int = 0,
    val totalEntries: Int = 0,
    val retryAt: Long? = null,
)

internal fun formatWorkflowySyncTime(timestampMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(timestampMs).atZone(zone)
        .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX", Locale.ROOT))

/** Device-local status, scoped to the profile and reset when its API credential is replaced. */
internal class WorkflowyExportStatusStore(private val preferences: SharedPreferences) {
    private fun key(profileId: String, field: String) = "$profileId:$field"

    fun read(profileId: String): WorkflowyExportStatus {
        // One preference snapshot, so the outcome and its completion time cannot disagree.
        val values = preferences.all
        fun value(field: String) = values[key(profileId, field)]
        return WorkflowyExportStatus(
            latestOutcome = when (value("outcome")) {
                "success" -> WorkflowySyncOutcome.SUCCESS
                "error" -> WorkflowySyncOutcome.ERROR
                else -> null
            },
            lastAttemptAt = value("attempt_at") as? Long,
            lastSuccessAt = value("success_at") as? Long,
            lastSuccessEntries = value("success_entries") as? Int,
            lastErrorAt = value("error_at") as? Long,
            lastErrorMessage = value("error_message") as? String,
            retryAt = value("retry_at") as? Long,
        )
    }

    fun success(profileId: String, at: Long, entries: Int): Boolean =
        preferences.edit()
            .putString(key(profileId, "outcome"), "success")
            .putLong(key(profileId, "attempt_at"), at)
            .putLong(key(profileId, "success_at"), at)
            .putInt(key(profileId, "success_entries"), entries)
            .remove(key(profileId, "retry_at"))
            .commit()

    // Only the runtime's fixed, allowlisted diagnostics may be passed here.
    fun failure(profileId: String, at: Long, safeMessage: String, retryAt: Long? = null) {
        preferences.edit()
            .putString(key(profileId, "outcome"), "error")
            .putLong(key(profileId, "attempt_at"), at)
            .putLong(key(profileId, "error_at"), at)
            .putString(key(profileId, "error_message"), safeMessage)
            .apply {
                if (retryAt != null) putLong(key(profileId, "retry_at"), retryAt)
                else remove(key(profileId, "retry_at"))
            }
            .commit()
    }

    fun clear(profileId: String) {
        val edit = preferences.edit().remove(profileId)
        listOf("outcome", "attempt_at", "success_at", "success_entries", "error_at", "error_message", "retry_at")
            .forEach { edit.remove(key(profileId, it)) }
        edit.apply()
    }
}
