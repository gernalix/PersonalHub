package com.gernalix.sostanze.notifications

import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.personalhub.core.database.DatabaseProfiles

enum class SostanzeRandomAlertWindow(val millis: Long) {
    HOUR(60L * 60L * 1000L),
    DAY(24L * 60L * 60L * 1000L);

    companion object {
        fun parse(value: String): SostanzeRandomAlertWindow =
            entries.firstOrNull { it.name == value } ?: DAY
    }
}

data class SostanzeRandomAlertConfig(
    val substanceId: Long,
    val label: String,
    val enabled: Boolean,
    val count: Int,
    val window: SostanzeRandomAlertWindow,
    val scheduledAtMs: List<Long>,
) {
    val identity: String = "substance-$substanceId"
}

object SostanzeRandomAlertStore {
    private const val PREFS = "sostanze_random_alerts"
    private const val IDS = "ids"
    private val entryKey = Regex("[0-9]+\\.(label|enabled|count|window|scheduled)")

    private fun preferences(context: Context): SharedPreferences =
        if (DatabaseProfiles.activeProfileId(context) != DatabaseProfiles.DEFAULT_PROFILE_ID) {
            DatabasePreferences(context, PREFS)
        } else {
            DatabasePreferences.fromLegacy(context, PREFS, ::portableChoice)
        }

    private fun portableChoice(key: String, value: Any?): Boolean = if (key == IDS) value is Set<*> else when (entryKey.matchEntire(key)?.groupValues?.get(1)) {
        "scheduled" -> value is Set<*>
        "enabled" -> value is Boolean
        "count" -> value is Int
        "label", "window" -> value is String
        else -> false
    }

    internal fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        if (snapshot.profileId == DatabaseProfiles.DEFAULT_PROFILE_ID) {
            snapshot.seedLegacyPreferences(context, PREFS, ::portableChoice)
        } else snapshot.seedPreferences(PREFS) { emptyMap<String, Any?>() }
    }

    internal fun migrateForBackup(context: Context) { preferences(context) }

    internal fun legacySchedules(context: Context): List<Pair<String, Long>> {
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return legacy.getStringSet(IDS, emptySet()).orEmpty().mapNotNull(String::toLongOrNull).flatMap { id ->
            legacy.getStringSet("$id.scheduled", emptySet()).orEmpty().mapNotNull { instant ->
                instant.toLongOrNull()?.let { "substance-$id" to it }
            }
        }
    }

    fun read(context: Context, substanceId: Long, label: String = ""): SostanzeRandomAlertConfig =
        read(preferences(context).all, substanceId, label)

    private fun read(settings: Map<String, *>, substanceId: Long, label: String = ""): SostanzeRandomAlertConfig {
        val prefix = "$substanceId."
        val scheduled = (settings[prefix + "scheduled"] as? Set<*>).orEmpty()
            .mapNotNull { (it as? String)?.toLongOrNull() }
            .sorted()
        return SostanzeRandomAlertConfig(
            substanceId = substanceId,
            label = settings[prefix + "label"]?.toString() ?: label,
            enabled = settings[prefix + "enabled"]?.toString().equals("true", ignoreCase = true),
            count = (settings[prefix + "count"]?.toString()?.toIntOrNull() ?: 0).coerceAtLeast(0),
            window = SostanzeRandomAlertWindow.parse(settings[prefix + "window"]?.toString().orEmpty()),
            scheduledAtMs = scheduled,
        )
    }

    fun all(context: Context): List<SostanzeRandomAlertConfig> {
        val settings = preferences(context).all
        return (settings[IDS] as? Set<*>).orEmpty()
            .mapNotNull { (it as? String)?.toLongOrNull() }
            .map { read(settings, it) }
    }

    fun write(context: Context, config: SostanzeRandomAlertConfig) {
        val prefs = preferences(context)
        val ids = prefs.getStringSet(IDS, emptySet()).orEmpty() + config.substanceId.toString()
        val prefix = "${config.substanceId}."
        prefs.edit {
            putStringSet(IDS, ids)
                .putString(prefix + "label", config.label)
                .putBoolean(prefix + "enabled", config.enabled)
                .putInt(prefix + "count", config.count.coerceAtLeast(0))
                .putString(prefix + "window", config.window.name)
                .putStringSet(prefix + "scheduled", config.scheduledAtMs.map { it.toString() }.toSet())
        }
    }
}

fun planSostanzeRandomAlertInstants(
    nowMs: Long,
    count: Int,
    window: SostanzeRandomAlertWindow,
    nextOffsetMs: (Long) -> Long,
): List<Long> {
    val cleanCount = count.coerceAtLeast(0)
    if (cleanCount == 0) return emptyList()
    val windowMs = window.millis.coerceAtLeast(cleanCount.toLong())
    val values = linkedSetOf<Long>()
    var attempts = 0
    while (values.size < cleanCount && attempts < cleanCount * 8) {
        attempts += 1
        values.add(nowMs + nextOffsetMs(windowMs).coerceIn(1L, windowMs))
    }
    var fallback = nowMs + 1L
    while (values.size < cleanCount) {
        values.add(fallback)
        fallback += 1L
    }
    return values.sorted()
}
