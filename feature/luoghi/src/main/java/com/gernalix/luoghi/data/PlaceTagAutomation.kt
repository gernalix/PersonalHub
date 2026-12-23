package com.gernalix.luoghi.data

import com.gernalix.luoghi.capsules.places.PlaceAutoTags
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.HubTagProvenance
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.gernalix.personalhub.core.location.PublicPlace
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Only called inside the Places mutation lock and a Room transaction. Remember every suggestion
 * already considered, including existing manual assignments and archived tags. A subsequent
 * manual removal, rename or merge must win over a rescan. Store no duplicate geometry or visits.
 */
internal class PlaceTagAutomation(db: PersonalHubDatabase) {
    private val engine = SharedTagEngine(db)
    private val sql = db.openHelper.writableDatabase
    private val document = sql.query("SELECT json FROM hub_preferences WHERE namespace=?", arrayOf(KEY)).use {
        if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
    }
    private var changed = false

    fun needs(uuid: String, tags: Set<String>): Boolean {
        val previous = seen(uuid)
        return tags.any { SharedTagEngine.normalize(it) !in previous }
    }

    private fun seen(uuid: String): Set<String> {
        val values = document.optJSONArray(uuid) ?: return emptySet()
        return (0 until values.length()).mapTo(mutableSetOf()) { values.getString(it) }
    }

    suspend fun assign(place: PlaceEntity, raw: String? = null, match: PublicPlace? = null,
        recurring: Map<String, Set<String>> = emptyMap()) {
        val previous = seen(place.uuid)
        val suggestions = PlaceAutoTags.fromSaved(place.nickname, raw, match, recurring)
            .map(SharedTagEngine::normalize).filter { it.isNotBlank() && it !in previous }.distinct()
        if (suggestions.isEmpty()) return
        val target = HubEntityRef("places", "place", place.uuid)
        val assigned = engine.tags(target).mapTo(hashSetOf()) { it.normalizedName }
        val ids = suggestions.filterNot { it in assigned }.mapNotNull { name ->
            val id = UUID.nameUUIDFromBytes("PersonalHub/Places/tag/$name".toByteArray()).toString()
            engine.createStable(id, HubTagNamespaces.PLACES, name).takeUnless { it.archived }?.id
        }
        engine.assign(target, ids, HubTagProvenance.AUTOMATIC)
        document.put(place.uuid, JSONArray(previous + suggestions))
        changed = true
    }

    fun forget(uuid: String) {
        if (document.remove(uuid) != null) changed = true
    }

    fun flush() {
        if (changed) sql.execSQL("INSERT OR REPLACE INTO hub_preferences(namespace,json) VALUES(?,?)",
            arrayOf(KEY, document.toString()))
    }

    companion object {
        private const val KEY = "places.automatic-tags.v1"
    }
}
