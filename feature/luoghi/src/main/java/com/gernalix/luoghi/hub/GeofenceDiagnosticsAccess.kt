package com.gernalix.luoghi.hub

import android.content.Context
import com.gernalix.luoghi.BuildConfig
import com.gernalix.luoghi.capsules.geofence.GeofenceDiagnosticJournal
import com.gernalix.luoghi.capsules.geofence.GeofenceVisitHistory
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Read-only owner boundary used by the private Settings screen and authenticated Data Bridge. */
object GeofenceDiagnosticsAccess {
    suspend fun read(context: Context, profile: String, kind: String, fromMs: Long, toMs: Long,
        query: String?, before: String?, limit: Int): JSONObject = withContext(Dispatchers.IO) {
        check(!BuildConfig.PLAY_DISTRIBUTION && DatabaseProfiles.activeProfileId(context) == profile)
        require(query == null || query.length <= 200)
        val result = if (kind == "visit") {
            val db = PersonalHubDatabase.get(context)
            check(DatabaseProfiles.activeProfileId(context) == profile)
            GeofenceVisitHistory.page(db.openHelper.readableDatabase, fromMs, toMs, query, before, limit)
        } else GeofenceDiagnosticJournal.page(context, profile, kind, fromMs, toMs, query, before, limit)
        check(DatabaseProfiles.activeProfileId(context) == profile)
        result
    }
}
