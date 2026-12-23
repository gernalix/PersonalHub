package com.gernalix.luoghi.hub

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import java.util.Locale
import com.gernalix.luoghi.R
import com.gernalix.personalhub.core.hubcontext.*

internal fun HubPlaceAddress.placeFields(): List<HubValue> = buildList {
    addAll(parts.values("address", includeBuilding = false))
    val info = metadata ?: return@buildList
    val brand = (info.optJSONObject("extratags")?.opt("brand") as? String)?.trim().orEmpty()
    val provider = (info.opt("name") as? String).orEmpty()
    // A reverse geocoder can return a neighbouring shop. Require a verified catalog or name match.
    if (!info.has("catalog_id") && (name.isBlank() || listOf(provider, brand).none { hubValueName(it) == hubValueName(name) })) {
        return@buildList
    }
    val category = (info.opt("category") as? String).orEmpty()
    val type = (info.opt("type") as? String).orEmpty()
    if (type.isNotBlank() && type !in setOf("yes", "no", "unknown", "unclassified", "administrative", "district")) {
        add(HubValue("place.type", type.replace('_', ' ').replaceFirstChar(Char::uppercase),
            HubValueKey.Field("place.type", category, type)))
    }
    if (brand.isNotEmpty()) add(HubValue("place.brand", brand))
}

internal suspend fun HubValueBuilder.loadPlaceValues(context: Context) {
    val saved = hubPlaceAddresses(context)
    for (place in saved.values) {
        record(HubValueRecord(place.ref, place.name.ifBlank { context.getString(R.string.unnamed_place) }, place.address),
            place.placeFields() + place.extraLocationValues())
    }
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    db.query("""SELECT p.uuid, p.source_app, p.radius_m, f.enabled, f.enter_enabled, f.enter_action, f.exit_enabled, f.exit_action
        FROM places p LEFT JOIN place_geofence_configs f ON f.place_uuid=p.uuid""").use { c ->
        while (c.moveToNext()) {
            val ref = saved[c.getString(0)]?.ref ?: continue
            c.getString(1)?.takeIf(String::isNotBlank)?.let { source ->
                val label = when (source) {
                    "manual" -> context.getString(R.string.links_manual)
                    "HubContext", "Luoghi" -> context.getString(R.string.app_name)
                    else -> source
                }
                add(ref,hubField("place.source",R.string.links_created, label, source))
            }
            if (!c.isNull(2)) {
                val metres = c.getDouble(2).toBigDecimal().stripTrailingZeros().toPlainString()
                add(ref,hubField("place.radius",R.string.radius, "$metres m", metres))
            }
            if (c.isNull(3)) continue // No configuration is different from an explicit off state.
            val enabled = c.getInt(3) != 0
            add(ref,hubField("place.fence", R.string.links_detection, context.getString(
                if (enabled) R.string.links_on else R.string.links_off), enabled.toString()))
            for (arriving in listOf(true,false)) {
                val i = if (arriving) 4 else 6
                val action = if (c.getInt(i)==0) "OFF" else c.getString(i+1)
                val label = when (action) {
                    "NOTIFY" -> R.string.geofence_action_notify
                    "AUTOMATIC_VISIT" -> R.string.links_auto
                    "OFF" -> R.string.geofence_action_off
                    else -> continue
                }
                add(ref,hubField(if(arriving)"place.enter" else "place.exit",
                    if(arriving) R.string.links_enter else R.string.links_exit, context.getString(label),action))
            }
        }
    }
    db.query("SELECT place_uuid,alias,app_scope FROM place_aliases").use { c ->
        while (c.moveToNext()) saved[c.getString(0)]?.let {
            add(it.ref,hubField("place.alias",R.string.links_alias,c.getString(1),scope=c.getString(2).orEmpty()))
        }
    }
    loadVisitValues(context, db, saved)
}

/** A same-name lookup is a text search. Only the canonical place ID may create a relationship. */
internal fun HubPlaceAddress.extraLocationValues(): List<HubValue> = buildList {
    if (name.isNotBlank()) add(hubField("place.name", R.string.links_same_name, name))
    addAll(parts.values("address", true).filter { it.field == "address.building" })
    val info = metadata ?: return@buildList
    val area = info.optJSONObject("address")
    val nation = parts.countryCode?.lowercase(Locale.ROOT) ?: parts.country?.let(::hubValueName)
    fun attribute(key: String, caption: Int, source: org.json.JSONObject?, vararg keys: String, scope: String? = "") {
        if (scope == null) return
        val label = keys.firstNotNullOfOrNull { (source?.opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) } ?: return
        add(hubField("place.$key", caption, label, scope = scope))
    }
    attribute("postcode", R.string.links_postal, area, "postcode",scope=nation)
    attribute("municipality", R.string.links_municipal, area, "municipality",scope=nation)
    attribute("region", R.string.links_region, area, "state","region",scope=nation)
    val city = parts.city
    if (nation != null && !city.isNullOrBlank()) {
        attribute("district", R.string.links_district, area, "city_district","district",scope="$nation/${hubValueName(city)}")
    }
    val extra = info.optJSONObject("extratags")
    if (!info.has("catalog_id") && (name.isBlank() || listOf(info.optString("name"), extra?.optString("brand").orEmpty())
        .none { hubValueName(it) == hubValueName(name) })) return@buildList
    attribute("category", R.string.links_category, info, "category","class")
    attribute("operator", R.string.links_operator, extra, "operator")
    attribute("cuisine", R.string.links_cuisine, extra, "cuisine")
    attribute("access", R.string.links_access, extra, "wheelchair")
}
