package com.gernalix.sostanze.widget

import android.content.Context
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.WidgetBackupBindings
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot

object SubstancesWidgetPrefs {
    private const val PREFS = "substances_widget_prefs"

    private fun legacyTargets(context: Context, profile: String, adoptOwner: Boolean): Map<Int, String> {
        val active = DatabaseProfiles.activeProfileId(context)
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return legacy.all.mapNotNull { (key, value) ->
            if (!key.startsWith("substance_") || value !is Long) return@mapNotNull null
            val id = key.removePrefix("substance_").toIntOrNull() ?: return@mapNotNull null
            val owner = legacy.getString("profile_$id", null) ?: active.also {
                if (adoptOwner) check(legacy.edit().putString("profile_$id", it).commit())
            }
            if (owner == profile) id to value.toString() else null
        }.toMap()
    }

    private fun bindings(context: Context) = WidgetBackupBindings(context, "sostanze").also { bindings ->
        bindings.migrate { legacyTargets(context, DatabaseProfiles.activeProfileId(context), adoptOwner = true) }
    }

    internal fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        WidgetBackupBindings.prepareSnapshot(context, "sostanze", snapshot) {
            legacyTargets(context, snapshot.profileId, adoptOwner = false)
        }
    }

    fun migrateForBackup(context: Context) { bindings(context) }

    fun save(context: Context, appWidgetId: Int, substanceId: Long) =
        bindings(context).save(appWidgetId, substanceId.toString())

    fun read(context: Context, appWidgetId: Int): Long? =
        bindings(context).read(appWidgetId)?.toLongOrNull()

    fun delete(context: Context, appWidgetIds: IntArray) {
        bindings(context).delete(appWidgetIds)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        appWidgetIds.forEach { editor.remove("substance_$it").remove("profile_$it") }
        check(editor.commit())
    }

    fun restore(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) =
        bindings(context).remap(oldWidgetIds, newWidgetIds)
}
