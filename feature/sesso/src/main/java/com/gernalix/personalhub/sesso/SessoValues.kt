package com.gernalix.personalhub.sesso

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.SexEncounter
import com.gernalix.personalhub.core.hubcontext.*

internal fun encounterRef(id: String) = HubEntityRef("sesso", "encounter", id)

internal fun SexEncounter.characteristics(context: Context): List<HubValue> = buildList {
    fun answer(field: String, flag: Boolean?, positive: Int, negative: Int) {
        if (flag == null) return
        add(HubValue(field, context.getString(if (flag) positive else negative),
            HubValueKey.Field("sesso.$field", "", flag.toString())))
    }
    answer("anal", anale, R.string.sex_anal, R.string.sex_no_anal)
    answer("oral", orale, R.string.sex_oral, R.string.sex_no_oral)
    answer("manual", masturbazione, R.string.sex_manual, R.string.sex_no_manual)
    answer("topped", io_scopo, R.string.sex_topped, R.string.sex_not_topped)
    answer("partner_topped", lui_scopa, R.string.sex_partner_topped, R.string.sex_partner_not_topped)
    answer("gave_oral", io_succhio, R.string.sex_gave_oral, R.string.sex_no_gave_oral)
    answer("received_oral", lui_succhia, R.string.sex_received_oral, R.string.sex_no_received_oral)
    answer("dominant", dom, R.string.sex_dominant, R.string.sex_not_dominant)
    answer("group", gruppo, R.string.sex_group, R.string.sex_no_group)
    answer("cruising", cruising, R.string.sex_cruising, R.string.sex_no_cruising)
    answer("substances", sostanze, R.string.sex_substances, R.string.sex_no_substances)
    answer("condomless", bb, R.string.sex_condomless, R.string.sex_condom)
    answer("initiative", mia_iniz, R.string.sex_initiative, R.string.sex_no_initiative)
    answer("enjoyment", gli_piacque, R.string.sex_enjoyment, R.string.sex_no_enjoyment)
    answer("kink", kink, R.string.sex_kink, R.string.sex_no_kink)
    answer("pain", dolore, R.string.sex_pain, R.string.sex_no_pain)
    answer("ejaculation", eiaculazione, R.string.sex_ejaculation, R.string.sex_no_ejaculation)
    answer("manual_ejaculation", viene_sega, R.string.sex_manual_ejaculation, R.string.sex_no_manual_ejaculation)
    answer("lubricant", lube, R.string.sex_lubricant, R.string.sex_no_lubricant)
    dove_sborra?.trim()?.takeIf(String::isNotEmpty)?.let {
        add(HubValue("location", context.getString(R.string.sex_ejaculation_location, it),
            HubValueKey.Field("sesso.location", "", hubValueName(it))))
    }
    voto?.let { add(HubValue("rating", context.getString(R.string.sex_rating, it), HubValueKey.Field("sesso.rating", "", it.toString()))) }
    answer("encounter.libido", libido, R.string.links_libido, R.string.links_no_libido)
    answer("encounter.conversation", chiacchiere, R.string.links_conversation, R.string.links_no_conversation)
    answer("encounter.offered", droghe_offerte, R.string.links_offered, R.string.links_no_offered)
    answer("encounter.overdose", overdose, R.string.links_overdose, R.string.links_no_overdose)
    answer("encounter.record", record, R.string.links_record, R.string.links_no_record)
    if (!workflowy.isNullOrBlank()) add(HubValue("encounter.notes", context.getString(R.string.links_workflowy)))
    fine?.takeIf { it > inizio }?.let { add(hubDuration(it - inizio)) }
    if (!video.isNullOrBlank()) add(HubValue("video", context.getString(R.string.sex_has_video)))
    if (!audio.isNullOrBlank()) add(HubValue("audio", context.getString(R.string.sex_has_audio)))
}

internal fun HubValueBuilder.loadEncounters(context: Context, data: SessoState) {
    val people = data.catalog.people.associate { it.id to it.label }
    val places = data.catalog.places.associate { it.id to it.label }
    val sessions = data.catalog.sessions.associate { it.id to it.label }
    // The legacy references are meaningful only when reused. They are never person or place identities.
    val groupFields = listOf(
        Triple("encounter.sesh", R.string.links_sesh, SexEncounter::sesh_id),
        Triple("encounter.group", R.string.links_encounter_group, SexEncounter::orgia_id),
        Triple("encounter.cruising", R.string.links_cruising, SexEncounter::cruising_id),
    )
    val repeated = groupFields.associate { (field, _, get) ->
        field to data.encounters.distinctBy { it.id }.mapNotNull { get(it)?.trim()?.takeIf(String::isNotEmpty) }
            .groupingBy { it }.eachCount().filterValues { it >= 2 }.keys
    }
    for (row in data.encounters) {
        val fields = buildList {
            row.partner_id?.let { id -> people[id]?.let { add(HubValue("partner", it, HubEntityRef("people", "person", id))) } }
            row.luogo_id?.let { id -> places[id]?.let { add(HubValue("place", it, HubEntityRef("places", "place", id))) } }
            row.timer_session_id?.let { id -> sessions[id]?.let { add(HubValue("session", it, HubEntityRef("timer", "session", id))) } }
            addAll(row.characteristics(context))
            for ((field, label, get) in groupFields) {
                val reference = get(row)?.trim() ?: continue
                if (reference in repeated.getValue(field)) add(hubField(field, label, reference, reference))
            }
        }
        record(HubValueRecord(encounterRef(row.id), people[row.partner_id] ?: context.getString(R.string.sex_encounter),
            places[row.luogo_id], row.inizio), fields)
    }
}
