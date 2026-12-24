package com.example.multitimetracker.widget

import android.content.Context
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.WidgetBackupBindings
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot

internal object QuickSessionWidgetPrefs {
    private const val PREFS = "quick_task_widget_prefs"
    private const val LAST_REMAP = "last_remap"

    private fun legacyTargets(context: Context, profile: String): Map<Int, String> {
        val local = legacy(context).all
        // A profile which hasn't been opened yet will replay the entire launcher journal.
        // Seed it with the IDs from before the first remap, even for overlapping ranges.
        val prefix = if (LAST_REMAP in local) "original_" else "profile_"
        return local.mapNotNull { (key, owner) ->
            if (owner != profile || !key.startsWith(prefix)) return@mapNotNull null
            key.removePrefix(prefix).toIntOrNull()?.let { it to profile }
        }.toMap()
    }

    private fun bindings(context: Context) = WidgetBackupBindings(context, "quick_session").also { bindings ->
        bindings.migrate { legacyTargets(context, DatabaseProfiles.activeProfileId(context)) }
    }

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        WidgetBackupBindings.prepareSnapshot(context, "quick_session", snapshot) { legacyTargets(context, snapshot.profileId) }
    }

    fun migrateForBackup(context: Context) { bindings(context) }

    fun register(context: Context, id: Int) = DatabaseGate.access {
        val local = legacy(context)
        val key = "profile_$id"
        if (local.contains(key)) return@access
        val active = DatabaseProfiles.activeProfileId(context)
        bindings(context).save(id, active)
        check(local.edit().putString(key, active).commit())
    }

    fun canRun(context: Context, id: Int): Boolean {
        val active = DatabaseProfiles.activeProfileId(context)
        return legacy(context).getString("profile_$id", null) == active && bindings(context).read(id) == active
    }

    fun restore(context: Context, oldIds: IntArray, newIds: IntArray) = DatabaseGate.access {
        if (oldIds.size != newIds.size || oldIds.contentEquals(newIds)) return@access
        val local = legacy(context)
        val change = oldIds.joinToString() + "->" + newIds.joinToString()
        bindings(context).remap(oldIds, newIds)
        if (local.getString(LAST_REMAP, null) == change) return@access

        // The device-local owner is also checked on tap. Move it before onUpdate can
        // register a restored widget against a different, currently active profile.
        val before = local.all
        val edit = local.edit()
        if (LAST_REMAP !in before) {
            before.forEach { (key, owner) ->
                if (key.startsWith("profile_") && owner is String) {
                    edit.putString("original_" + key.removePrefix("profile_"), owner)
                }
            }
        }
        oldIds.forEach { edit.remove("profile_$it") }
        oldIds.forEachIndexed { index, old ->
            val owner = before["profile_$old"] as? String
            if (owner != null) edit.putString("profile_${newIds[index]}", owner)
        }
        check(edit.putString(LAST_REMAP, change).commit())
    }

    fun delete(context: Context, ids: IntArray) = DatabaseGate.access {
        bindings(context).delete(ids)
        val edit = legacy(context).edit()
        ids.forEach { edit.remove("profile_$it") }
        check(edit.commit())
    }

    private fun legacy(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
