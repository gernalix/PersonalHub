package com.example.multitimetracker.widget

import android.content.Context
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.WidgetBackupBindings
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot

object QuickEventWidgetPrefs {
    private const val PREFS = "quick_event_widget_prefs"
    private const val TEMPLATE_PREFIX = "template:"
    private const val MACRO_PREFIX = "macro:"

    private fun legacyTargets(context: Context, profile: String): Map<Int, String> {
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return legacy.all.mapNotNull { (key, value) ->
            if (!key.startsWith("target_") || value !is String) return@mapNotNull null
            val id = key.removePrefix("target_").toIntOrNull() ?: return@mapNotNull null
            if (legacy.getString("profile_$id", null) == profile) id to value else null
        }.toMap()
    }

    private fun bindings(context: Context) = WidgetBackupBindings(context, "quick_event").also { bindings ->
        bindings.migrate { legacyTargets(context, DatabaseProfiles.activeProfileId(context)) }
    }

    internal fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        WidgetBackupBindings.prepareSnapshot(context, "quick_event", snapshot) { legacyTargets(context, snapshot.profileId) }
    }

    internal fun migrateForBackup(context: Context) { bindings(context) }

    fun save(context: Context, appWidgetId: Int, target: QuickEventTarget) {
        val encoded = when (target) {
            is QuickEventTarget.Template -> "$TEMPLATE_PREFIX${target.templateId}"
            is QuickEventTarget.Macro -> "$MACRO_PREFIX${target.macroId}"
        }
        bindings(context).save(appWidgetId, encoded)
    }

    fun read(context: Context, appWidgetId: Int): QuickEventTarget? {
        val raw = bindings(context).read(appWidgetId) ?: return null
        return when {
            raw.startsWith(TEMPLATE_PREFIX) -> raw.removePrefix(TEMPLATE_PREFIX).toLongOrNull()?.let(QuickEventTarget::Template)
            raw.startsWith(MACRO_PREFIX) -> raw.removePrefix(MACRO_PREFIX).toLongOrNull()?.let(QuickEventTarget::Macro)
            else -> null
        }
    }

    internal fun restore(context: Context, oldIds: IntArray, newIds: IntArray) =
        bindings(context).remap(oldIds, newIds)

    fun delete(context: Context, appWidgetIds: IntArray) {
        bindings(context).delete(appWidgetIds)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        appWidgetIds.forEach { editor.remove("target_$it").remove("profile_$it") }
        check(editor.commit())
    }
}
