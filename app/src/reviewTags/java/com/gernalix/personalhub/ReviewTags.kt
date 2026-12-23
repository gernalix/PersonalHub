package com.gernalix.personalhub

import android.content.Context
import android.content.SharedPreferences
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import org.json.JSONArray

internal fun installReviewTags(marker: SharedPreferences) {
    check(marker.getBoolean("gallery", false))
    val extra = JSONArray(marker.getString("extra", "[]"))
    val owner = marker.getString("profile", null)
    HubContextRuntime.installValueSources(
        com.supercontacts.app.hub.PeopleValueSource,
        com.gernalix.personalhub.sesso.api.EncounterValueSource,
        com.gernalix.personalhub.shipments.api.ShipmentValueSource,
        com.gernalix.personalhub.notifications.api.NotificationValueSource,
        object : HubValueSource {
            override fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
                if (profile != owner) return
                val snapshot = index.build()
                fun group(ref: HubEntityRef) = if (ref.moduleId == "shipments") "parcel" else ref.entityKind
                val selected = (0 until extra.length()).map { extra.getJSONObject(it) }.filter { row ->
                    val ref = HubEntityRef(row.getString("module"), row.getString("kind"), row.getString("id"))
                    ref in targets || snapshot.records(ref.moduleId, ref.entityKind).any { it.ref == ref }
                }.map { row ->
                    val ref = HubEntityRef(row.getString("module"), row.getString("kind"), row.getString("id"))
                    ref.moduleId to group(ref)
                }.toSet()
                for (n in 0 until extra.length()) {
                    val row = extra.getJSONObject(n)
                    val ref = HubEntityRef(row.getString("module"), row.getString("kind"), row.getString("id"))
                    if (ref.moduleId to group(ref) !in selected) continue
                    if (snapshot.records(ref.moduleId, ref.entityKind).none { it.ref == ref }) {
                        index.record(HubValueRecord(ref, row.getString("label"), destination = null))
                    }
                    val values = row.getJSONArray("tags")
                    for (j in 0 until values.length()) {
                        val label = values.getString(j)
                        index.add(ref, HubValue("tag", label, HubEntityRef("tags", "tag",
                            "${ref.moduleId}/${group(ref)}/$label"), true))
                    }
                }
            }
        },
    )
}
