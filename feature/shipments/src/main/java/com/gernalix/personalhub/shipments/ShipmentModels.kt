package com.gernalix.personalhub.shipments

import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

internal enum class Carrier(val label: String, val domains: Set<String>, val website: String?) {
    DAO("dao", setOf("dao.as"), "https://dao.as/find-din-pakke/"),
    GLS("GLS", setOf("gls.dk", "gls-group.com"), "https://gls-group.com/DK/en/parcel-tracking"),
    POSTNORD("PostNord", setOf("postnord.dk", "postnord.com"), "https://www.postnord.dk/"),
    BRING("Bring", setOf("bring.dk", "bring.com"), "https://www.bring.dk/"),
    OTHER("Other", emptySet(), null),
}

internal enum class ShipmentStatus(val label: String) {
    ARRIVING("On the way"), OUT_FOR_DELIVERY("Out for delivery"), PICKUP("Ready for pickup"),
    DELIVERED("Delivered"), RETURNED("Returned");

    val closed get() = this == DELIVERED || this == RETURNED
}

internal data class Shipment(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val carrier: Carrier = Carrier.OTHER,
    val tracking: Set<String> = emptySet(),
    val status: ShipmentStatus? = null,
    val statusEventId: String? = null,
    val etaEventId: String? = null,
    val deadlineEventId: String? = null,
    val orderId: String? = null,
    val placeId: String? = null,
    val shop: String = "",
    val pickupCode: String = "",
    val link: String = "",
    val eta: LocalDate? = null,
    val deadline: LocalDate? = null,
    val notes: String = "",
    val reminders: Boolean = true,
    val manualFields: Set<String> = emptySet(),
    val events: List<ShipmentEvent> = emptyList(),
)

internal data class ShipmentEvent(
    val id: String = UUID.randomUUID().toString(),
    val date: Instant,
    val status: ShipmentStatus?,
    val note: String = "",
    val source: String? = null,
    val messageKeys: Set<String> = emptySet(),
    val signature: String? = null,
    val eta: LocalDate? = null,
    val deadline: LocalDate? = null,
)

internal data class ShipmentOrder(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val reference: String = "",
    val sender: String? = null,
    val payments: Set<String> = emptySet(),
    val products: Set<String> = emptySet(),
)

internal data class ShipmentsState(
    val shipments: List<Shipment> = emptyList(),
    val orders: List<ShipmentOrder> = emptyList(),
    val packs: List<ParserPack> = emptyList(),
    val unavailable: Set<String> = emptySet(),
    val deletedTracking: Set<String> = emptySet(),
    val notified: Set<String> = emptySet(),
    val attemptedReminders: Set<String> = emptySet(),
) {
    fun withReminderReceipts(keys: Set<String>) =
        copy(notified = notified + keys, attemptedReminders = attemptedReminders - keys)
}

internal fun trackingCode(value: String): String? = value.trim().uppercase(Locale.ROOT)
    .takeIf { it.matches(Regex("[A-Z0-9][A-Z0-9-]{3,63}")) && it.any(Char::isDigit) }

internal fun orderReference(value: String): String? =
    value.trim().takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) }

internal fun safeTrackingLink(value: String): String? {
    val raw = value.trim()
    if (raw.length > 1024 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    return raw.takeIf {
        uri.scheme.equals("https", true) && uri.host?.contains('.') == true &&
            uri.rawUserInfo == null && uri.port in setOf(-1, 443)
    }
}

internal fun fingerprint(vararg fields: String): String = MessageDigest.getInstance("SHA-256").run {
    fields.forEach { field ->
        val bytes = field.toByteArray(Charsets.UTF_8)
        update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        update(':'.code.toByte())
        update(bytes)
    }
    digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

internal fun Shipment.trackingKeys() = tracking.map { "${carrier.name}:$it" }.toSet()

internal fun ShipmentsState.saveShipment(shipment: Shipment, previous: Shipment?, now: Instant): ShipmentsState {
    require(shipment.title.isNotBlank() && shipment.title.length <= 160) { "Enter a name (maximum 160 characters)" }
    require(shipment.tracking.size <= 12 && shipment.tracking.all { trackingCode(it) == it }) { "Check the tracking codes" }
    require(shipment.link.isBlank() || safeTrackingLink(shipment.link) != null) { "Use a valid HTTPS link" }
    require(shipment.notes.length <= 4000 && shipment.shop.length <= 220 && shipment.pickupCode.length <= 80) {
        "Notes, pickup point, or pickup code are too long"
    }
    require(shipment.orderId == null || orders.any { it.id == shipment.orderId }) { "Order not available" }
    val current = shipments.find { it.id == shipment.id }
    require(current == previous) { "This shipment changed. Reopen it and try again." }
    require(shipments.none { other ->
        other.id != shipment.id && (other.carrier == shipment.carrier || Carrier.OTHER in setOf(other.carrier, shipment.carrier)) &&
            other.tracking.any(shipment.tracking::contains)
    }) { "A shipment with this tracking number already exists" }
    val manualFields = shipment.manualFields + buildSet {
        if (previous?.status != shipment.status) add("status")
        if (previous?.eta != shipment.eta) add("eta")
        if (previous?.deadline != shipment.deadline) add("deadline")
        if (previous?.shop.orEmpty() != shipment.shop) add("shop")
        if (previous?.link.orEmpty() != shipment.link) add("link")
        if (previous?.pickupCode.orEmpty() != shipment.pickupCode) add("pickupCode")
    }
    val statusChange = previous?.status != shipment.status
    val event = if (statusChange) ShipmentEvent(date = now, status = shipment.status, note = "Status set manually") else null
    val saved = shipment.copy(manualFields = manualFields, events = shipment.events + listOfNotNull(event),
        statusEventId = event?.id ?: shipment.statusEventId)
    return copy(shipments = shipments.filterNot { it.id == shipment.id } + saved,
        deletedTracking = deletedTracking - shipment.trackingKeys())
}

internal fun ShipmentsState.deleteShipment(id: String): ShipmentsState {
    val shipment = shipments.find { it.id == id } ?: return this
    return copy(shipments = shipments.filterNot { it.id == id }, deletedTracking = deletedTracking + shipment.trackingKeys(),
        notified = notified.filterNot { it.startsWith("$id/") }.toSet(),
        attemptedReminders = attemptedReminders.filterNot { it.startsWith("$id/") }.toSet(),
        unavailable = unavailable - shipment.events.flatMap { it.messageKeys }.toSet())
}

internal fun ShipmentsState.deleteOrder(id: String) = copy(
    orders = orders.filterNot { it.id == id },
    shipments = shipments.map { if (it.orderId == id) it.copy(orderId = null) else it },
)
