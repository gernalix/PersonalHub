package com.gernalix.personalhub.core.database

import android.content.Context
import android.content.SharedPreferences
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Widget choices follow the profile backup. Launcher IDs are scoped to the original
 * installation. The launcher's ID changes are replayed when an inactive profile is opened.
 */
class WidgetBackupBindings(context: Context, kind: String) {
    private val app = context.applicationContext
    private val profile = DatabaseProfiles.activeProfileId(app)
    private val installation = installationId(app)
    private val preferences = DatabasePreferences(app, namespace(kind, profile, installation))
    private val launcher = app.getSharedPreferences("widget_installation_identity", Context.MODE_PRIVATE)
    private val changesKey = "changes.$kind.$installation"

    fun migrate(legacy: () -> Map<Int, String>) = DatabaseGate.access {
        val before = preferences.all
        updateLive(before, preparedValues(before, legacy, launcherChanges()))
    }

    fun read(id: Int): String? = DatabaseGate.access {
        applyLauncherChanges()
        preferences.getString(key(id), null)
    }

    fun save(id: Int, value: String) = DatabaseGate.access {
        applyLauncherChanges()
        check(preferences.edit().putString(key(id), value).commit())
    }

    fun delete(ids: IntArray) = recordLauncherChange(ids, intArrayOf())

    /** Legacy target keys still use the launcher's original IDs, even for an unopened profile. */
    fun deleteWithLegacyTargets(ids: IntArray, legacy: SharedPreferences, targetPrefix: String) = DatabaseGate.access {
        // For a restore 1 -> 2, 2 -> 3, deleting 2 must only erase the source of 1 -> 2.
        // Replay the same journal before recording the deletion, using each old ID as its value.
        val original = legacy.all.keys.mapNotNull { name ->
            if (!name.startsWith(targetPrefix)) return@mapNotNull null
            name.removePrefix(targetPrefix).toIntOrNull()?.let { key(it) to it.toString() }
        }.toMap()
        val sources = replayChanges(original, launcherChanges())
        delete(ids)
        val editor = legacy.edit()
        ids.forEach { id ->
            val source = sources[key(id)] as? String ?: return@forEach
            editor.remove("$targetPrefix$source").remove("profile_$source")
        }
        check(editor.commit())
    }

    fun remap(oldIds: IntArray, newIds: IntArray) {
        if (oldIds.size == newIds.size && !oldIds.contentEquals(newIds)) recordLauncherChange(oldIds, newIds)
    }

    private fun recordLauncherChange(oldIds: IntArray, newIds: IntArray) = DatabaseGate.access {
        if (oldIds.isEmpty()) return@access
        val changes = launcherChanges()
        val next = JSONObject().put("old", JSONArray(oldIds.toList())).put("new", JSONArray(newIds.toList()))
        if (changes.optJSONObject(changes.length() - 1)?.toString() != next.toString()) {
            check(launcher.edit().putString(changesKey, changes.put(next).toString()).commit())
        }
        applyLauncherChanges()
    }

    private fun applyLauncherChanges() {
        val before = preferences.all
        updateLive(before, replayChanges(before, launcherChanges()))
    }

    private fun updateLive(before: Map<String, *>, after: Map<String, *>) {
        if (before == after) return
        val edit = preferences.edit()
        (before.keys - after.keys).forEach(edit::remove)
        after.forEach { (key, value) ->
            if (before[key] == value && before.containsKey(key)) return@forEach
            when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                else -> error("Unsupported launcher preference mutation")
            }
        }
        check(edit.commit())
    }

    private fun launcherChanges() = JSONArray(launcher.getString(changesKey, "[]"))

    companion object {
        /** Uses the existing device identity; never assigns old IDs to another installation. */
        fun prepareSnapshot(context: Context, kind: String, snapshot: ProfileBackupSnapshot, legacy: () -> Map<Int, String>) {
            val installation = installationId(context.applicationContext)
            val launcher = context.getSharedPreferences("widget_installation_identity", Context.MODE_PRIVATE)
            val changes = JSONArray(launcher.getString("changes.$kind.$installation", "[]"))
            snapshot.updatePreferences(namespace(kind, snapshot.profileId, installation)) { before ->
                preparedValues(before, legacy, changes)
            }
        }

        private fun preparedValues(before: Map<String, *>, legacy: () -> Map<Int, String>, changes: JSONArray): Map<String, *> {
            val result = before.toMutableMap()
            if (!JSONObject(before).optBoolean("migrated", false)) {
                legacy().forEach { (id, target) -> if (!result.containsKey(key(id))) result[key(id)] = target }
                result["migrated"] = true
            }
            return replayChanges(result, changes)
        }

        private fun replayChanges(before: Map<String, *>, changes: JSONArray): Map<String, *> {
            val cursor = JSONObject(before).optInt("launcher_cursor", 0).coerceIn(0, changes.length())
            if (cursor == changes.length()) return before
            val current = before.mapNotNull { (key, value) ->
                if (!key.startsWith("id_") || value !is String) null
                else key.removePrefix("id_").toIntOrNull()?.let { it to value }
            }.toMap()
            val targets = current.toMutableMap()
            for (index in cursor until changes.length()) {
                val change = changes.getJSONObject(index)
                val old = change.getJSONArray("old")
                val new = change.getJSONArray("new")
                val values = (0 until old.length()).map { targets.remove(old.getInt(it)) }
                for (position in 0 until new.length()) values[position]?.let { targets[new.getInt(position)] = it }
            }
            return before.toMutableMap().apply {
                (current.keys - targets.keys).forEach { remove(key(it)) }
                targets.forEach { (id, value) -> put(key(id), value) }
                put("launcher_cursor", changes.length())
            }
        }

        private fun namespace(kind: String, profile: String, installation: String) = "widget_bindings.$kind.$profile.$installation"
        private fun key(id: Int) = "id_$id"

        @Synchronized private fun installationId(context: Context): String {
            val prefs = context.getSharedPreferences("widget_installation_identity", Context.MODE_PRIVATE)
            return prefs.getString("id", null) ?: UUID.randomUUID().toString().also {
                check(prefs.edit().putString("id", it).commit())
            }
        }
    }
}
