package com.example.multitimetracker.hub

import android.content.Context
import android.content.Intent
import com.example.multitimetracker.MainActivity
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.DatabaseGate
import org.json.JSONObject

/** History owns a local chain reference, not a fabricated globally canonical entity ID.
 * Resolve only on explicit navigation; no legacy normalization or write while reading. */
object TimerChainHistoryRoute {
    fun editIntent(context: Context, localId: String): Intent? {
        val id = localId.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val exists = DatabaseGate.access {
            PersonalHubDatabase.get(context).openHelper.readableDatabase
                .query("SELECT json FROM snapshot WHERE id=1").use { cursor ->
                if (!cursor.moveToFirst()) false else {
                    val chains = JSONObject(cursor.getString(0)).optJSONArray("chains")
                    val chain = chains?.let { array -> (0 until array.length()).map(array::getJSONObject)
                        .filter { it.optLong("id") == id }.singleOrNull() }
                    chain != null && !chain.optBoolean("isDeleted")
                }
                }
        }
        if (!exists) return null
        return Intent(context, MainActivity::class.java).setAction(Intent.ACTION_EDIT)
            .setData(HubDeepLinkContract.moduleUri("timer", "chainId" to id.toString()))
            .putExtra(HubDeepLinkContract.EXTRA_ACTION, HubDeepLinkContract.ACTION_EDIT)
    }
}
