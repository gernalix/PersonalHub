package com.gernalix.personalhub.shipments

import org.json.JSONArray
import org.json.JSONObject
import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

internal const val MAX_PACK_BYTES = 24 * 1024
internal const val MAX_MAIL_TEXT = 32 * 1024

internal data class ShipmentMail(
    val from: String, val subject: String, val text: String, val authenticatedDomain: String?,
    val received: Instant, val parcel: JSONObject? = null,
)

internal enum class Field { TRACKING, ORDER, SHOP, DEADLINE, ETA, PICKUP_CODE }
internal enum class CaptureKind(val expression: String, val max: Int) {
    TOKEN("[A-Za-z0-9._-]", 80), DATE("[0-9./-]", 10), TEXT("[^\\r\\n]", 220);
}
internal data class Capture(val field: Field, val labels: List<String>, val kind: CaptureKind, val min: Int, val max: Int) {
    private val pattern = Regex("${kind.expression}{$min,$max}")

    fun values(lines: List<String>): Set<String> = lines.mapNotNull { line ->
        val label = line.substringBefore(':').trim()
        if (':' !in line || labels.none { it.equals(label, ignoreCase = true) }) return@mapNotNull null
        line.substringAfter(':').trim().takeIf { it.length in min..max && pattern.matches(it) }
    }.toSet()
}
internal data class StatusRule(val status: ShipmentStatus, val phrases: List<String>)

internal data class ParserPack(
    val id: String, val version: Int, val carrier: Carrier, val senders: Set<String>,
    val subjects: List<String>, val statuses: List<StatusRule>, val captures: List<Capture>,
) {
    fun encode() = JSONObject().put("format", 1).put("id", id).put("version", version).put("carrier", carrier.name)
        .put("senders", JSONArray(senders.sorted())).put("subjects", JSONArray(subjects))
        .put("statuses", JSONArray(statuses.map { JSONObject().put("status", it.status.name).put("phrases", JSONArray(it.phrases)) }))
        .put("captures", JSONArray(captures.map {
            JSONObject().put("field", it.field.name).put("labels", JSONArray(it.labels))
                .put("class", it.kind.name).put("min", it.min).put("max", it.max)
        }))
}

internal fun mailbox(header: String): String? {
    if (header.length > 320 || header.any(Char::isISOControl)) return null
    val value = header.trim().let { if (it.endsWith(">")) it.substringAfterLast('<').dropLast(1) else it }
    return value.lowercase(Locale.ROOT).takeIf {
        it.matches(Regex("[a-z0-9!#$%&'*+/=?^_`{|}~.-]{1,64}@${domainPattern.pattern}"))
    }
}
private val domainPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?){1,8}")
private fun validSender(value: String) = if ('@' in value) mailbox(value) == value else domainPattern.matches(value)

internal fun readParserPack(input: InputStream): ParserPack {
    val bytes = ByteArray(MAX_PACK_BYTES + 1)
    var size = 0
    while (size < bytes.size) {
        val count = input.read(bytes, size, bytes.size - size)
        if (count < 0) break
        require(count > 0) { "Reading the Parser Pack stopped" }
        size += count
    }
    require(size <= MAX_PACK_BYTES) { "Parser Pack is too large" }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, size)).toString()
    return decodePack(text)
}

internal fun decodePack(text: String): ParserPack {
    require(text.toByteArray().size <= MAX_PACK_BYTES) { "Parser Pack is too large" }
    return JsonReader(StringReader(text)).use { reader ->
        fun read(depth: Int): Any {
            require(depth <= 8) { "JSON troppo annidato" }
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(!has(key)) { "Chiave JSON duplicata" }
                        put(key, read(depth + 1))
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                    reader.beginArray()
                    while (reader.hasNext()) put(read(depth + 1))
                    reader.endArray()
                }
                JsonToken.STRING -> reader.nextString()
                JsonToken.NUMBER -> reader.nextString().toIntOrNull() ?: error("The format accepts only integers")
                else -> error("Unsupported JSON value")
            }
        }
        val root = read(0) as? JSONObject ?: error("Parser Pack must be a JSON object")
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Data after the Parser Pack" }
        decodePack(root)
    }
}

internal fun decodePack(root: JSONObject): ParserPack {
    root.requireKeys("format", "id", "version", "carrier", "senders", "subjects", "statuses", "captures")
    require(root.integer("format", 1..1) == 1)
    val id = root.get("id") as? String ?: error("Missing ID")
    require(id.matches(Regex("[a-z][a-z0-9.-]{2,39}")) && !id.startsWith("builtin.")) { "Invalid or reserved ID" }
    val senders = root.getJSONArray("senders").strings(1..12, 254)
    require(senders.all(::validSender)) { "Use exact sender addresses or domains in lowercase" }
    val captures = root.getJSONArray("captures").objects(1..Field.entries.size).map { capture ->
        capture.requireKeys("field", "labels", "class", "min", "max")
        val field = Field.valueOf(capture.getString("field"))
        val kind = CaptureKind.valueOf(capture.getString("class"))
        val expected = when (field) {
            Field.ETA, Field.DEADLINE -> CaptureKind.DATE
            Field.SHOP -> CaptureKind.TEXT
            else -> CaptureKind.TOKEN
        }
        require(kind == expected) { "Capture class incompatible with the field" }
        val min = capture.integer("min", 1..kind.max)
        val labels = capture.getJSONArray("labels").strings(1..12, 70)
        require(labels.none { ':' in it }) { "Invalid capture label" }
        Capture(field, labels, kind, min, capture.integer("max", min..kind.max))
    }
    require(captures.map { it.field }.distinct().size == captures.size && captures.any { it.field == Field.TRACKING || it.field == Field.ORDER }) {
        "Use unique fields and include a tracking number or order reference"
    }
    val statuses = root.getJSONArray("statuses").objects(0..5).map { rule ->
        rule.requireKeys("status", "phrases")
        StatusRule(ShipmentStatus.valueOf(rule.getString("status")), rule.getJSONArray("phrases").strings(1..12, 120))
    }
    require(statuses.map { it.status }.distinct().size == statuses.size)
    val phrases = statuses.flatMap { rule -> rule.phrases.map { it.lowercase(Locale.ROOT) } }
    require(phrases.distinct().size == phrases.size) { "The same sentence indicates several states" }
    return ParserPack(id, root.integer("version", 1..99999), Carrier.valueOf(root.getString("carrier")),
        senders.toSet(), root.getJSONArray("subjects").strings(1..12, 100), statuses, captures)
}

private fun JSONObject.requireKeys(vararg keys: String) {
    require(this.keys().asSequence().toSet() == keys.toSet()) { "Missing or unknown JSON fields" }
}
private fun JSONObject.integer(name: String, range: IntRange): Int =
    (get(name) as? Int)?.takeIf { it in range } ?: error("Integer out of range: $name")

private fun JSONArray.objects(range: IntRange): List<JSONObject> {
    require(length() in range) { "Number of rules out of range" }
    return List(length()) { getJSONObject(it) }
}

private fun JSONArray.strings(range: IntRange, max: Int): List<String> {
    require(length() in range) { "Number of values out of range" }
    val values = List(length()) {
        (get(it) as? String)?.takeIf { value -> value.length in 1..max && value.trim() == value && value.none(Char::isISOControl) }
            ?: error("Invalid text in the Parser Pack")
    }
    require(values.map { it.lowercase(Locale.ROOT) }.distinct().size == values.size) { "Duplicate values in the Parser Pack" }
    return values
}

internal data class ParsedShipment(
    val carrier: Carrier, val tracking: String?, val reference: String?, val sender: String, val packId: String,
    val status: ShipmentStatus?, val shop: String?, val eta: LocalDate?, val deadline: LocalDate?, val pickupCode: String?,
    val link: String?,
)

internal fun ShipmentsState.activate(pack: ParserPack): ShipmentsState {
    val previous = packs.find { it.id == pack.id }
    require(previous == null || pack.version > previous.version) { "The version must be newer" }
    require(previous != null || packs.size < 16) { "Limit of 16 active Parser Packs" }
    require(packs.none { installed ->
        installed.id != pack.id && installed.senders.any { sender ->
            pack.senders.any { other -> sender == other || sender.substringAfter('@') == other || other.substringAfter('@') == sender }
        } && installed.subjects.any { subject -> pack.subjects.any { other ->
            subject.contains(other, true) || other.contains(subject, true)
        } }
    }) { "The sender and subject overlap another Parser Pack" }
    val active = packs.filterNot { it.id == pack.id } + pack
    val domains = active.flatMap { it.senders }.map { it.substringAfter('@') }.toSet()
    require(domains.sumOf { it.length + 8 } <= 3000) { "Too many Gmail domains in active Parser Packs" }
    return copy(packs = active)
}

internal fun parseShipment(mail: ShipmentMail, packs: List<ParserPack>, preview: Boolean = false): ParsedShipment? {
    val sender = mailbox(mail.from) ?: return null
    val domain = sender.substringAfter('@')
    if (!preview && domain != mail.authenticatedDomain?.lowercase(Locale.ROOT)) return null
    if (mail.subject.length > 500) return null
    fun matches(pack: ParserPack) = (sender in pack.senders || domain in pack.senders) &&
        pack.subjects.any { mail.subject.contains(it, true) }
    val custom = packs.filter(::matches)
    if (custom.size > 1) return null
    val pack = custom.singleOrNull() ?: builtInPacks.singleOrNull(::matches) ?: return null
    val parcel = mail.parcel?.takeIf { it.optString("@type") == "ParcelDelivery" }
    val lines = mail.text.take(MAX_MAIL_TEXT).lineSequence().map(String::trim)
        .filter { it.length in 1..400 }.take(400).toList()
    val candidates = pack.captures.associate { it.field to it.values(lines) }
    fun scalar(field: Field, structured: String? = null): String? =
        (candidates[field].orEmpty() + listOfNotNull(structured?.takeIf { it.isNotBlank() && it.length <= 220 })).singleOrNull()
    val rawTracking = candidates[Field.TRACKING].orEmpty() + listOfNotNull(parcel?.optString("trackingNumber")?.takeIf(String::isNotBlank))
    val codes = rawTracking.map(::trackingCode)
    val tracking = codes.filterNotNull().distinct()
    if (codes.any { it == null } || tracking.size > 1) return null
    val reference = scalar(Field.ORDER, parcel?.optJSONObject("partOfOrder")?.optString("orderNumber"))?.let(::orderReference)
    if (tracking.isEmpty() && reference == null) return null
    val explicit = pack.statuses.filter { rule ->
        rule.phrases.any { phrase -> phrase.equals(mail.subject.trim(), true) || lines.any { it.equals(phrase, true) } }
    }.map { it.status }
    val status = explicit.distinct().singleOrNull()
    val link = parcel?.optString("trackingUrl")?.let(::safeTrackingLink)?.takeIf {
        java.net.URI(it).host.lowercase(Locale.ROOT).let { host ->
            pack.carrier.domains.any { official -> host == official || host == "www.$official" }
        }
    }
    return ParsedShipment(pack.carrier, tracking.singleOrNull(), reference, sender, pack.id, status,
        scalar(Field.SHOP), scalar(Field.ETA, parcel?.optString("expectedArrivalUntil"))?.let(::parseShipmentDate),
        scalar(Field.DEADLINE)?.let(::parseShipmentDate), scalar(Field.PICKUP_CODE), link)
}

private val shipmentDateFormats = listOf(DateTimeFormatter.ISO_LOCAL_DATE) +
    listOf("d-M-uuuu", "d.M.uuuu", "d/M/uuuu").map {
        DateTimeFormatter.ofPattern(it, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    }

internal fun parseShipmentDate(value: String): LocalDate? = shipmentDateFormats.firstNotNullOfOrNull { format ->
    runCatching { LocalDate.parse(value.trim(), format) }.getOrNull()?.takeIf { it.year in 2000..2100 }
}

private val builtInPacks = Carrier.entries.filter { it != Carrier.OTHER }.map { carrier ->
    ParserPack("builtin.${carrier.name.lowercase(Locale.ROOT)}", 1, carrier, carrier.domains,
        listOf("pakke", "forsendelse", "parcel", "shipment", "tracking", "afhentning", "levering"),
        listOf(
            StatusRule(ShipmentStatus.ARRIVING, listOf("Din pakke er på vej", "Pakken er på vej", "Your parcel is on its way")),
            StatusRule(ShipmentStatus.OUT_FOR_DELIVERY, listOf("Din pakke er ude til levering", "Your parcel is out for delivery")),
            StatusRule(ShipmentStatus.PICKUP, listOf("Din pakke er klar til afhentning", "Pakken er klar til afhentning", "Din pakke er klar til at blive hentet", "Your parcel is ready for pickup")),
            StatusRule(ShipmentStatus.DELIVERED, listOf("Din pakke er leveret", "Din pakke er afhentet", "Your parcel has been delivered")),
            StatusRule(ShipmentStatus.RETURNED, listOf("Din pakke er returneret", "Pakken er returneret til afsender", "Your parcel has been returned")),
        ), listOf(
            Capture(Field.TRACKING, listOf("Pakkenummer", "Forsendelsesnummer", "Forsendelsesnr.", "Tracking number", "Kollinummer", "Track ID"), CaptureKind.TOKEN, 4, 64),
            Capture(Field.ORDER, listOf("Ordrenummer", "Ordre nr.", "Order number"), CaptureKind.TOKEN, 1, 80),
            Capture(Field.SHOP, listOf("Pakkeshop", "Afhentningssted", "Pickup point", "daoSHOP"), CaptureKind.TEXT, 1, 220),
            Capture(Field.DEADLINE, listOf("Afhent senest", "Sidste afhentningsdag", "Pickup deadline"), CaptureKind.DATE, 8, 10),
            Capture(Field.ETA, listOf("Forventet levering", "Forventet leveringsdato", "Estimated delivery"), CaptureKind.DATE, 8, 10),
            Capture(Field.PICKUP_CODE, listOf("Afhentningskode", "Hentekode", "Pickup code"), CaptureKind.TOKEN, 1, 80),
        ))
}
