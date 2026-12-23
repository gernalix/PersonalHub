package com.gernalix.personalhub.sesso.api

import android.content.Context
import android.content.Intent
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.sesso.R
import com.gernalix.personalhub.sesso.SessoActivity
import com.gernalix.personalhub.sesso.encounterRef

object EncounterValueSource : HubValueSource {
    internal const val EXTRA_RECORD = "sesso.record"
    internal const val EXTRA_PROFILE = "sesso.profile"

    override fun dated(context: Context, profile: String, start: Long, end: Long, limit: Int): List<HubValueRecord> =
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT id,inizio FROM sex_encounters WHERE inizio>=? AND inizio<? ORDER BY inizio DESC LIMIT ?",
            arrayOf(start,end,limit.toLong()),
        ).use { c -> buildList {
            while (c.moveToNext()) add(HubValueRecord(encounterRef(c.getString(0)),context.getString(R.string.sex_encounter),at=c.getLong(1)))
        } }

    override fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
        if (targets.none { it.moduleId in setOf("people", "places", "timer") }) return
        PersonalHubDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT id,inizio,partner_id,luogo_id,timer_session_id FROM sex_encounters",
        ).use { c ->
            while (c.moveToNext()) {
                val row = HubValueRecord(encounterRef(c.getString(0)), context.getString(R.string.sex_encounter), at = c.getLong(1))
                listOfNotNull(c.getString(2)?.let { HubEntityRef("people", "person", it) },
                    c.getString(3)?.let { HubEntityRef("places", "place", it) },
                    c.getString(4)?.let { HubEntityRef("timer", "session", it) })
                    .filter(targets::contains).forEach { index.link(it, row) }
            }
        }
    }

    override fun intent(context: Context, profile: String, ref: HubEntityRef): Intent? =
        if (ref.moduleId == "sesso" && ref.entityKind == "encounter")
            Intent(context, SessoActivity::class.java).putExtra(EXTRA_RECORD, ref.canonicalId).putExtra(EXTRA_PROFILE, profile)
        else null
}
