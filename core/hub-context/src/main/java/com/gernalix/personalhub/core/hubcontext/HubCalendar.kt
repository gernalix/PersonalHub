package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import com.gernalix.personalhub.core.ui.HubTimeFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.IsoFields

/** A displayed whole second defines an elapsed-time bucket. Predicted and observed intervals stay distinct. */
fun hubDuration(durationMs: Long, field: String = "calendar.duration", caption: Int = R.string.links_duration) =
    hubField(field, caption, HubTimeFormat.compactDuration(durationMs), (durationMs / 1000).toString())

fun hubDay(day: LocalDate) = hubField("calendar.date", R.string.links_date, HubTimeFormat.localDate(day, "d MMM yyyy"),day.toString())

internal fun dayFields(day: LocalDate, text: (Int) -> String): List<HubValue> {
    val weekend = day.dayOfWeek.value >= 6
    val week = day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
    val weekYear = day.get(IsoFields.WEEK_BASED_YEAR)
    return listOf(
        hubDay(day),
        hubField("calendar.weekday", R.string.links_weekday, HubTimeFormat.localDate(day, "EEEE"), day.dayOfWeek.name),
        hubField("calendar.week", R.string.links_week, "$weekYear · W$week", "$weekYear-$week"),
        hubField("calendar.month", R.string.links_month, HubTimeFormat.localDate(day, "MMMM yyyy"), day.withDayOfMonth(1).toString()),
        hubField("calendar.year", R.string.links_year, day.year.toString()),
        hubField("calendar.weekend", R.string.links_day_type,
            text(if (weekend) R.string.links_weekend else R.string.links_workweek), weekend.toString())
    )
}

/** Only dated, first-party rows, before loading any backlinks. Midnight is not inferred for date-only records. */
internal fun HubValueBuilder.includeCalendar(context: Context, zone: ZoneId = ZoneId.systemDefault()) {
    val byDay = mutableMapOf<LocalDate, List<HubValue>>()
    val byMinute = mutableMapOf<Int, List<HubValue>>()
    val previous = mutableMapOf<Pair<String, String>, Long>()
    for (row in records.values.filter { it.at != null }.sortedBy { it.at }) {
        val stamp = row.at ?: continue
        val time = Instant.ofEpochMilli(stamp).atZone(zone)
        val day = time.toLocalDate()
        byDay.getOrPut(day) { dayFields(day, context::getString) }.forEach { add(row.ref, it) }
        val hour = time.hour
        byMinute.getOrPut(hour * 60 + time.minute) {
            val period = when (hour) {
                in 5..11 -> R.string.links_morning
                in 12..17 -> R.string.links_afternoon
                in 18..21 -> R.string.links_evening
                else -> R.string.links_night
            }
            listOf(
                hubField("calendar.clock", R.string.links_time, HubTimeFormat.pattern(stamp, "HH:mm", zone)),
                hubField("calendar.hour", R.string.links_hour, HubTimeFormat.pattern(stamp, "HH:00", zone)),
                hubField("calendar.period", R.string.links_period, context.getString(period)),
            )
        }.forEach { add(row.ref, it) }
        // Keep comparisons within the same series. A visit must not become the preceding timer session.
        val key = row.groupModule to row.ref.entityKind
        val before = previous.put(key, stamp)
        if (before != null && stamp > before) {
            val gap = hubDuration(stamp - before, "calendar.gap", R.string.links_gap)
            add(row.ref, gap.copy(key = (gap.key as HubValueKey.Field).copy(scope = "${key.first}/${key.second}")))
        }
    }
}
