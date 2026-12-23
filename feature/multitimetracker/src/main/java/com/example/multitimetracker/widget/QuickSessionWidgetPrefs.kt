package com.example.multitimetracker.widget

import android.content.Context
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.WidgetBackupBindings
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot

internal object QuickSessionWidgetPrefs {
    private const val PREFS = "quick_task_widget_prefs"

    private fun legacyTargets(context: Context, profile: String): Map<Int, String> =
        legacy(context).all.mapNotNull { (key, owner) ->
            if (owner != profile || !key.startsWith("profile_")) return@mapNotNull null
            key.removePrefix("profile_").toIntOrNull()?.let { it to profile }
        }.toMap()

    private fun bindings(context: Context) = WidgetBackupBindings(context, "quick_session").also { bindings ->
        bindings.migrate { legacyTargets(context, DatabaseProfiles.activeProfileId(context)) }
    }

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        WidgetBackupBindings.prepareSnapshot(context, "quick_session", snapshot) { legacyTargets(context, snapshot.profileId) }
    }

    fun migrateForBackup(context: Context) { bindings(context) }

    fun register(context: Context, id: Int) {
        val local = legacy(context)
        val key = "profile_$id"
        if (local.contains(key)) return
        val active = DatabaseProfiles.activeProfileId(context)
        bindings(context).save(id, active)
        check(local.edit().putString(key, active).commit())
    }

    fun canRun(context: Context, id: Int): Boolean {
        val active = DatabaseProfiles.activeProfileId(context)
        return legacy(context).getString("profile_$id", null) == active && bindings(context).read(id) == active
    }

    fun delete(context: Context, ids: IntArray) {
        bindings(context).delete(ids)
        val edit = legacy(context).edit()
        ids.forEach { edit.remove("profile_$it") }
        check(edit.commit())
    }

    private fun legacy(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
