package com.gernalix.personalhub.sesso

import com.gernalix.personalhub.core.database.SexEncounter
import dev.formhaus.core.json.*
import dev.formhaus.core.model.FormDefinition
import java.net.URI
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal data class Choice(val id: String, val label: String)
internal data class SessoCatalog(
    val people: List<Choice> = emptyList(),
    val places: List<Choice> = emptyList(),
    val sessions: List<Choice> = emptyList(),
) {
    fun options(key: String): List<Choice>? = when (key) {
        "partner_id" -> people
        "luogo_id" -> places
        "timer_session_id" -> sessions
        else -> null
    }
}

internal object SessoForm {
    private val dateFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")

    fun definition(raw: String, catalog: SessoCatalog, existing: SexEncounter?, restoring: JsonObject? = null): FormDefinition {
        val root = requireNotNull(JsonValue.parse(raw).objectValue).toMutableStringMap()
        val steps = requireNotNull(root["steps"]?.arrayValue).map { step ->
            val block = requireNotNull(step.objectValue).toMutableStringMap()
            val fields = requireNotNull(block["fields"]?.arrayValue).map { field ->
                val map = requireNotNull(field.objectValue).toMutableStringMap()
                val key = requireNotNull(map["key"]?.stringValue)
                catalog.options(key)?.let { choices ->
                    val selected = restoring?.get(key)?.stringValue?.takeIf(String::isNotBlank) ?: when (key) {
                        "partner_id" -> existing?.partner_id
                        "luogo_id" -> existing?.luogo_id
                        else -> existing?.timer_session_id
                    }
                    val retained = if (selected != null && choices.none { it.id == selected })
                        listOf(Choice(selected, "Previous reference not available")) else emptyList()
                    map["options"] = JsonValue.Array((listOf(Choice("", "None")) + retained + choices)
                        .distinctBy { it.id }.map {
                            JsonValue.Object(stringMapOf("value" to JsonValue.String(it.id), "label" to JsonValue.String(it.label)))
                        })
                }
                JsonValue.Object(map)
            }
            block["fields"] = JsonValue.Array(fields)
            JsonValue.Object(block)
        }
        root["steps"] = JsonValue.Array(steps)
        return FormDefinition(JsonValue.Object(root))
    }

    fun initial(existing: SexEncounter?, now: Long, zone: ZoneId = ZoneId.systemDefault()): JsonObject =
        MutableJsonObject().apply {
            fun text(key: String, value: String?) { if (value != null) this[key] = JsonValue.String(value) }
            fun bool(key: String, value: Boolean?) { if (value != null) this[key] = JsonValue.Bool(value) }
            text("inizio", displayDate(existing?.inizio ?: now, zone))
            text("fine", existing?.fine?.let { displayDate(it, zone) })
            if (existing != null) {
                text("partner_id", existing.partner_id); text("luogo_id", existing.luogo_id)
                text("timer_session_id", existing.timer_session_id); text("sesh_id", existing.sesh_id)
                text("orgia_id", existing.orgia_id); text("cruising_id", existing.cruising_id)
                bool("anale", existing.anale); bool("orale", existing.orale)
                bool("masturbazione", existing.masturbazione); bool("gruppo", existing.gruppo)
                bool("cruising", existing.cruising); bool("sostanze", existing.sostanze)
                bool("eiaculazione", existing.eiaculazione); bool("droghe_offerte", existing.droghe_offerte)
                bool("overdose", existing.overdose); bool("mia_iniz", existing.mia_iniz)
                bool("gli_piacque", existing.gli_piacque); bool("record", existing.record)
                bool("lui_succhia", existing.lui_succhia); bool("io_scopo", existing.io_scopo)
                bool("io_succhio", existing.io_succhio); bool("lui_scopa", existing.lui_scopa)
                bool("bb", existing.bb); bool("lube", existing.lube); bool("libido", existing.libido)
                bool("dom", existing.dom); bool("dolore", existing.dolore)
                bool("chiacchiere", existing.chiacchiere); bool("kink", existing.kink); bool("viene_sega", existing.viene_sega)
                existing.voto?.let { this["voto"] = JsonValue.Number(it) }
                text("video", existing.video); text("audio", existing.audio); text("workflowy", existing.workflowy)
                text("dove_sborra", existing.dove_sborra); text("notes", existing.notes)
            }
        }

    fun record(values: JsonObject, existing: SexEncounter?, now: Long, zone: ZoneId = ZoneId.systemDefault()): SexEncounter {
        fun text(key: String) = values[key]?.stringValue?.trim()?.takeIf { it.isNotEmpty() }
        fun bool(key: String) = values[key]?.boolValue
        fun enabled(key: String) = bool(key) == true
        fun conditional(flag: String, key: String) = if (enabled(flag)) bool(key) else null
        fun conditionalText(flag: String, key: String) = if (enabled(flag)) text(key) else null
        fun date(key: String, previous: Long?): Long? {
            val raw = text(key) ?: return null
            if (previous != null && raw == displayDate(previous, zone)) return previous
            val local = runCatching { LocalDateTime.parse(raw) }.getOrNull()
                ?: throw IllegalArgumentException("Invalid date and time: " + if (key == "inizio") "start" else "end")
            val offsets = zone.rules.getValidOffsets(local)
            require(offsets.isNotEmpty()) { "The indicated time does not exist in the current time zone" }
            return local.atOffset(offsets.first()).toInstant().toEpochMilli()
        }
        val start = date("inizio", existing?.inizio) ?: throw IllegalArgumentException("Enter the encounter start time")
        val end = date("fine", existing?.fine)
        require(end == null || end >= start) { "The end time cannot be before the start time" }
        val rating = values["voto"]?.takeUnless { it.isNull || it.stringValue?.isBlank() == true }?.let { value ->
            val number = value.numberValue ?: value.stringValue?.toDoubleOrNull()
            require(number != null && number.isFinite() && number in 1.0..10.0 && number == number.toInt().toDouble()) {
                "Enter a whole number from 1 to 10"
            }
            number.toInt()
        }
        fun link(key: String): String? = text(key)?.also {
            require(safeLink(it)) { "Invalid link: " + when (key) {
                "video" -> "video"; "audio" -> "audio"; else -> "Workflowy"
            } + ". Use an absolute HTTP(S) or Workflowy URL." }
        }
        return SexEncounter(
            id = existing?.id ?: UUID.randomUUID().toString(),
            inizio = start, fine = end,
            partner_id = text("partner_id"), luogo_id = text("luogo_id"), timer_session_id = text("timer_session_id"),
            sesh_id = conditionalText("sostanze", "sesh_id"), orgia_id = conditionalText("gruppo", "orgia_id"),
            cruising_id = conditionalText("cruising", "cruising_id"),
            anale = enabled("anale"), orale = enabled("orale"), masturbazione = enabled("masturbazione"),
            gruppo = enabled("gruppo"), cruising = enabled("cruising"), sostanze = enabled("sostanze"),
            eiaculazione = enabled("eiaculazione"),
            droghe_offerte = conditional("sostanze", "droghe_offerte"), overdose = conditional("sostanze", "overdose"),
            mia_iniz = bool("mia_iniz"), gli_piacque = bool("gli_piacque"), voto = rating,
            video = link("video"), audio = link("audio"), workflowy = link("workflowy"),
            lui_succhia = conditional("orale", "lui_succhia"), io_scopo = conditional("anale", "io_scopo"),
            io_succhio = conditional("orale", "io_succhio"), lui_scopa = conditional("anale", "lui_scopa"),
            bb = conditional("anale", "bb"), record = bool("record"), lube = conditional("anale", "lube"),
            libido = bool("libido"), dom = bool("dom"), dolore = bool("dolore"),
            dove_sborra = conditionalText("eiaculazione", "dove_sborra"), chiacchiere = bool("chiacchiere"),
            kink = bool("kink"), viene_sega = conditional("masturbazione", "viene_sega"),
            notes = text("notes"), created_at = existing?.created_at ?: now, updated_at = now,
        )
    }

    private fun displayDate(epoch: Long, zone: ZoneId) = dateFormat.format(Instant.ofEpochMilli(epoch).atZone(zone))

    /** Only open explicit user-entered links; never route an arbitrary intent: or file: URI. */
    fun safeLink(value: String): Boolean {
        if (value.length > 8192 || value.any { it.isISOControl() }) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase()) {
            "https", "http" -> !uri.host.isNullOrBlank() && uri.userInfo == null
            "workflowy" -> !uri.rawSchemeSpecificPart.isNullOrBlank()
            else -> false
        }
    }
}
