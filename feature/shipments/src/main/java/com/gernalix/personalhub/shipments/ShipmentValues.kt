package com.gernalix.personalhub.shipments

import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import java.net.URI
import java.util.Locale

internal fun Shipment.result() = HubValueRecord(
    HubEntityRef("shipments", "shipment", id), title,
    listOfNotNull(carrier.label, status?.label).joinToString(" · "), events.maxOfOrNull { it.date.toEpochMilli() },
)

internal fun ShipmentOrder.field() = HubValue("order", title, HubValueKey.Field("shipment.order", "", id))

internal fun ShipmentOrder.ref() = HubEntityRef("shipments", "order", id)
internal fun ShipmentStatus.previousState() = hubField("shipment.history", R.string.shipment_past, label, name)
internal fun ShipmentEvent.origin(manual: String) = hubField("shipment.origin", R.string.shipment_origin,
    source?.takeIf(String::isNotBlank)?.let { "Gmail · $it" } ?: manual,
    source?.takeIf(String::isNotBlank)?.let { "gmail:${hubValueName(it)}" } ?: "manual")

internal fun HubValueBuilder.loadShipmentValues(
    data: ShipmentsState, places: List<Choice>, string: (Int) -> String = Int::toString,
) {
    val labels = places.associate { it.id to it.label }
    val orders = data.orders.associateBy { it.id }
    for (order in data.orders) {
        record(HubValueRecord(order.ref(), order.title, order.reference.takeIf(String::isNotBlank)))
        // The configured sender identifies an order's mail rule. It is not a verified retailer.
        order.sender?.trim()?.takeIf(String::isNotEmpty)?.let {
            add(order.ref(), hubField("shipment.sender", R.string.shipment_from, it))
        }
    }
    for (row in data.shipments) {
        record(row.result(), buildList {
            if (row.carrier != Carrier.OTHER) add(HubValue("carrier", row.carrier.label,
                HubValueKey.Field("shipment.carrier", "", row.carrier.name)))
            row.status?.let { add(HubValue("status", it.label, HubValueKey.Field("shipment.status", "", it.name))) }
            val place = row.placeId
            if (place != null) {
                val name = labels[place]?.substringBefore(" · ") ?: row.shop
                if (name.isNotBlank()) add(HubValue("pickup", name, HubEntityRef("places", "place", place)))
            } else if (row.shop.isNotBlank()) {
                // This is a carrier-provided pickup field, never an identity link to a place or a vendor.
                add(HubValue("pickup", row.shop, HubValueKey.Field("shipment.pickup", row.carrier.name, hubValueName(row.shop))))
            }
            orders[row.orderId]?.let { add(it.field()) }
            row.eta?.let { add(hubField("shipment.eta", R.string.shipment_eta, it.displayDate(), it.toString())) }
            row.deadline?.let { add(hubField("shipment.deadline", R.string.shipment_deadline, it.displayDate(), it.toString())) }
            safeTrackingLink(row.link)?.let { url ->
                val domain = URI(url).host.lowercase(Locale.ROOT).removePrefix("www.")
                add(hubField("shipment.domain", R.string.shipment_tracking_domain, domain))
            }
            add(hubField("shipment.notifications", R.string.shipment_notifications,
                string(if (row.reminders) R.string.shipment_enabled else R.string.shipment_disabled), row.reminders.toString()))
            for (event in row.events) {
                event.status?.let { add(it.previousState()) }
                add(event.origin(string(R.string.shipment_manual)))
            }
        })
    }
}
