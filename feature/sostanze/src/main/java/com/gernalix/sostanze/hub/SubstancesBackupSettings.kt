package com.gernalix.sostanze.hub

import android.content.Context
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.sostanze.notifications.SostanzeNotificationWork
import com.gernalix.sostanze.notifications.SostanzeRandomAlertStore

object SubstancesBackupSettings {
    private fun portableTab(key: String, value: Any?) = key == "last_tab" && value is String

    internal fun tabs(context: Context) = DatabasePreferences.fromLegacy(context, "sostanze_ui", ::portableTab)

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        snapshot.seedLegacyPreferences(context, "sostanze_ui", ::portableTab)
        SostanzeRandomAlertStore.prepareSnapshot(context, snapshot)
        com.gernalix.sostanze.widget.SubstancesWidgetPrefs.prepareSnapshot(context, snapshot)
    }

    fun migrate(context: Context) {
        tabs(context)
        com.gernalix.sostanze.widget.SubstancesWidgetPrefs.migrateForBackup(context)
        SostanzeRandomAlertStore.migrateForBackup(context)
    }

    fun installNotificationUpdates(context: Context) = SostanzeNotificationWork.install(context)

}
