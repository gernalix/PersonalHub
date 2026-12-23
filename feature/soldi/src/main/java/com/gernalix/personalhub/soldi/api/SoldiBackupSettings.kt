package com.gernalix.personalhub.soldi.api

import android.content.Context
import com.gernalix.personalhub.core.database.DatabasePreferences
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.capsules.backup.ProfileBackupSnapshot
import com.gernalix.personalhub.soldi.BankingSecureStore

object SoldiBackupSettings {
    private val viewKeys = setOf("daily_balance", "hide_future", "ignore_transfers", "show_account_currency", "group_by_day")

    fun migrate(context: Context) {
        view(context)
        aliases(context)
        receiptOptions(context)
        if (DatabaseProfiles.activeProfileId(context) == DatabaseProfiles.DEFAULT_PROFILE_ID) {
            BankingSecureStore(context).migrateLegacyDataForBackup()
        }
    }

    private fun portableView(key: String, value: Any?) = value is Boolean && key in viewKeys
    private fun portableAlias(key: String, value: Any?) = key.startsWith("alias:") && value is String
    private fun portableReceiptOption(key: String, value: Any?) =
        key == "chatgpt_enrichment_enabled" && value is Boolean

    internal fun view(context: Context) = DatabasePreferences.fromLegacy(context, "soldi_view_v2", ::portableView)

    internal fun aliases(context: Context) =
        DatabasePreferences.fromLegacy(context, "soldi_receipt_product_aliases", ::portableAlias)

    internal fun receiptOptions(context: Context) =
        DatabasePreferences.fromLegacy(context, "soldi_receipt_import", ::portableReceiptOption)

    fun prepareSnapshot(context: Context, snapshot: ProfileBackupSnapshot) {
        snapshot.seedLegacyPreferences(context, "soldi_view_v2", ::portableView)
        snapshot.seedLegacyPreferences(context, "soldi_receipt_product_aliases", ::portableAlias)
        snapshot.seedLegacyPreferences(context, "soldi_receipt_import", ::portableReceiptOption)
        BankingSecureStore(context).prepareSnapshot(snapshot)
    }
}
