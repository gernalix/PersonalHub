package com.gernalix.sostanze.hub

import android.content.Context
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.sostanze.R
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.data.intakeAmount
import java.time.LocalDate
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale
import com.gernalix.personalhub.core.ui.HubTimeFormat

internal fun substanceRef(kind: String, id: Any) = HubEntityRef("substances", kind, id.toString())

internal fun doseValue(owner: HubEntityRef, value: Double, unit: String): HubValue? {
    if (!value.isFinite() || value <= 0.0 || unit.isBlank()) return null
    val amount = value.toBigDecimal().stripTrailingZeros().toPlainString()
    // Case matters for units, and a matching quantity in another substance is not a matching dose.
    return HubValue("dose", "$amount $unit", HubValueKey.Field("substances.dose", owner.canonicalId, "$amount ${unit.trim()}"))
}

internal fun unitValue(unit: String, stock: Boolean = false): HubValue? {
    val label = unit.trim().takeIf(String::isNotBlank) ?: return null
    return if (stock) hubField("stock.unit", R.string.links_stock_unit, label, label)
        else hubField("substances.unit", R.string.links_dose_unit, label, label)
}

private fun amount(value: Double) = value.toBigDecimal().stripTrailingZeros().toPlainString()

/** The two windows refer to different sides of an intake, even if the durations are equal. */
internal fun interactionInterval(context: Context, hours: Double, before: Boolean): HubValue? {
    if (!hours.isFinite() || hours < 0.0) return null
    val kind = if (before) "interaction.before" else "interaction.after"
    val count = amount(hours)
    val label = when {
        before && hours == 1.0 -> context.getString(R.string.interaction_one_hour_before)
        before -> context.getString(R.string.interaction_hours_before, count)
        hours == 1.0 -> context.getString(R.string.interaction_one_hour_after)
        else -> context.getString(R.string.interaction_hours_after, count)
    }
    return HubValue(kind, label, HubValueKey.Field(kind, "", count))
}

internal fun scheduledFields(times: String, mask: Int) = buildList {
    times.split(',').mapNotNull { runCatching { LocalTime.parse(it.trim()) }.getOrNull() }
        .distinct().sorted().forEach { add(hubField("substances.time",R.string.links_scheduled,it.toString())) }
    for (day in DayOfWeek.values()) if (mask and (1 shl (day.value-1)) != 0) {
        add(hubField("substances.weekday",R.string.links_substance_scheduled_day,day.getDisplayName(TextStyle.FULL,Locale.ENGLISH),day.name))
    }
}

/** Read the complete profile independently of the visible stock filter and intake-history page. */
fun HubValueBuilder.loadSubstanceValues(context: Context) {
    val db = PersonalHubDatabase.get(context).openHelper.readableDatabase
    val substances = mutableMapOf<Long, HubValue>()
    db.query("""SELECT id,canonical_id,name,type,prn,dose_per_intake,dose_unit,daily_frequency,
        dose_times_csv,days_mask,forever,archived,stock_unit FROM substances""").use { c ->
        while (c.moveToNext()) {
            val owner = substanceRef("substance", c.getString(1))
            val substance = HubValue("substance", c.getString(2), owner)
            substances[c.getLong(0)] = substance
            val type = when (c.getString(3)) {
                SubstanceTypes.FARMACO -> context.getString(R.string.drug)
                SubstanceTypes.INTEGRATORE -> context.getString(R.string.supplement)
                else -> null
            }
            record(HubValueRecord(owner, substance.label, type), buildList {
                add(substance)
                type?.let { add(HubValue("substances.type", it, HubValueKey.Field("substances.type", "", c.getString(3)))) }
                val prn = c.getInt(4) == 1
                add(HubValue("substances.prn", context.getString(if (prn) R.string.as_needed else R.string.links_regular)))
                doseValue(owner, c.getDouble(5), c.getString(6))?.let(::add)
                unitValue(c.getString(6))?.let(::add)
                unitValue(c.getString(12), stock = true)?.let(::add)
                if (!prn) {
                    if (c.getInt(7) > 0) add(hubField("substances.frequency",R.string.links_per_day,c.getInt(7).toString()))
                    addAll(scheduledFields(c.getString(8).orEmpty(), c.getInt(9)))
                }
                add(hubField("substances.permanent", R.string.links_treatment, context.getString(
                    if (c.getInt(10) == 1) R.string.links_ongoing else R.string.links_limited)))
                add(hubField("substances.state", R.string.links_status, context.getString(
                    if (c.getInt(11) == 1) R.string.links_archived else R.string.links_active)))
            }, localId = c.getString(0))
        }
    }
    db.query("""
        SELECT i.id,i.canonical_id,i.substance_id,i.dose,i.dose_unit,coalesce(nullif(i.timestamp_utc,0),i.timestamp_ms),
            i.quantity,p.canonical_id,p.prescription_epoch_day
        FROM intake_events i LEFT JOIN prescriptions p ON p.id=i.prescription_id AND p.substance_id=i.substance_id
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val source = substances[c.getLong(2)] ?: continue
            val dose = doseValue(requireNotNull(source.ref), intakeAmount(c.getDouble(3), c.getDouble(6)), c.getString(4))
            record(HubValueRecord(substanceRef("intake", c.getString(1)), source.label, dose?.label, c.getLong(5)),
                buildList {
                    add(source)
                    dose?.let { add(it) }
                    unitValue(c.getString(4))?.let(::add)
                    if (!c.isNull(7)) add(HubValue("prescription.source", LocalDate.ofEpochDay(c.getLong(8)).toString(),
                        substanceRef("prescription", c.getString(7)), captionRes = R.string.links_rx))
                }, localId = c.getString(0))
        }
    }
    db.query("""
        SELECT p.id,p.canonical_id,p.substance_id,p.dose_mg,p.prescription_epoch_day,
               coalesce(nullif(p.doctor_canonical_id,''),d.public_id),
               (SELECT nullif(trim(f.value),'') FROM contact_fields f JOIN contacts c ON c.id=f.contact_id
                WHERE c.public_id=coalesce(nullif(p.doctor_canonical_id,''),d.public_id) AND c.deleted_at IS NULL
                AND f.field_type IN ('name','nickname') AND f.custom_definition_id IS NULL
                ORDER BY f.field_type,f.is_primary DESC,f.position,f.id LIMIT 1),
               p.quantity_prescribed,p.package_dose_count,p.refill_every_months,p.frequency_count,p.frequency_period
        FROM prescriptions p LEFT JOIN contacts d ON d.id=p.doctor_contact_id AND d.deleted_at IS NULL
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val source = substances[c.getLong(2)] ?: continue
            val dose = doseValue(requireNotNull(source.ref), c.getDouble(3), "mg")
            val title = context.getString(R.string.linked_prescription, source.label)
            val date = LocalDate.ofEpochDay(c.getLong(4))
            val doctor = c.getString(5)?.let { HubValue("doctor", c.getString(6) ?: context.getString(R.string.linked_doctor),
                HubEntityRef("people", "person", it)) }
            record(HubValueRecord(substanceRef("prescription", c.getString(1)), title,
                listOfNotNull(date.toString(), dose?.label).joinToString(" · ")), buildList {
                addAll(listOfNotNull(source, dose, doctor))
                if (c.getDouble(7).isFinite() && c.getDouble(7) > 0) add(hubField("prescription.quantity",
                    R.string.links_rx_quantity, amount(c.getDouble(7))))
                if (c.getInt(8) > 0) add(hubField("prescription.pack", R.string.links_pack, c.getInt(8).toString()))
                if (c.getInt(9)>0) add(hubField("prescription.refill", R.string.links_months, c.getInt(9).toString()))
                val period = when (c.getString(11)) {
                    "WEEK" -> R.string.links_prescription_week
                    "DAY" -> R.string.links_day
                    else -> null
                }
                if (period != null && c.getInt(10)>0) add(hubField("prescription.frequency", R.string.links_frequency,
                    "${c.getInt(10)} / ${context.getString(period)}", "${c.getInt(10)}/${c.getString(11)}"))
                add(hubField("prescription.date", R.string.links_rx_date, date.toString()))
            }, localId = c.getString(0))
        }
    }
    db.query("""SELECT a.id,a.substance_id,a.delta,coalesce(nullif(a.timestamp_utc,0),a.timestamp_ms),s.stock_unit
        FROM stock_adjustments a JOIN substances s ON s.id=a.substance_id""").use { c ->
        while (c.moveToNext()) {
            val item = substances[c.getLong(1)] ?: continue
            val change = c.getDouble(2).takeIf(Double::isFinite) ?: continue
            val label = context.getString(when {
                change > 0 -> R.string.links_added
                change < 0 -> R.string.links_removed
                else -> R.string.links_same
            })
            val amount = (if (change > 0) "+" else "") + amount(change) + " " + c.getString(4)
            record(HubValueRecord(substanceRef("stock", c.getString(0)), item.label, amount, c.getLong(3), item.ref),
                listOfNotNull(item, hubField("stock.type",R.string.links_adjustment,label), unitValue(c.getString(4),stock = true)))
        }
    }
    db.query("""
        SELECT m.canonical_id,m.name,i.substance_id FROM macros m LEFT JOIN macro_items i ON i.macro_id=m.id
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val macro = substanceRef("macro", c.getString(0))
            record(HubValueRecord(macro, c.getString(1), destination = null))
            val subject = substances[c.getLong(2)]?.ref ?: continue
            // A tap group does not identify a macro. Only explicit memberships are authoritative.
            add(subject, HubValue("macro", c.getString(1), macro))
        }
    }
    db.query("""
        SELECT r.id,r.canonical_id,r.source_substance_id,t.target_substance_id,t.target_kind,
               r.avoid_before_hours,r.avoid_after_hours,r.enforcement
        FROM interaction_rules r LEFT JOIN interaction_targets t ON t.rule_id=r.id
    """.trimIndent()).use { c ->
        while (c.moveToNext()) {
            val source = substances[c.getLong(2)] ?: continue
            val ref = substanceRef("interaction_rule", c.getString(1))
            record(HubValueRecord(ref, context.getString(R.string.interaction_for, source.label)),
                listOf(source), localId = c.getString(0))
            val kind = when (c.getString(4)) {
                "SPECIFIC" -> R.string.links_specific
                "ALL_PRESENT_AND_FUTURE" -> R.string.links_all
                else -> null
            }
            if (kind != null) add(ref, hubField("interaction.target",R.string.links_target,context.getString(kind), c.getString(4)))
            if (c.getString(4) == "SPECIFIC" && !c.isNull(3)) substances[c.getLong(3)]?.let { add(ref, it.copy(field = "target")) }
            if (!c.isNull(5)) interactionInterval(context, c.getDouble(5), before = true)?.let { add(ref, it) }
            if (!c.isNull(6)) interactionInterval(context, c.getDouble(6), before = false)?.let { add(ref, it) }
            val enforcement = when (c.getString(7)) {
                "WARN" -> R.string.links_warn
                "BLOCK" -> R.string.links_block
                else -> null
            }
            if (enforcement != null) add(ref, hubField("interaction.mode", R.string.links_enforcement,
                context.getString(enforcement),c.getString(7)))
        }
    }
}
