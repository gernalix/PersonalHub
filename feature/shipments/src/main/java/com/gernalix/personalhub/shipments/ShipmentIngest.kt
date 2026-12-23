package com.gernalix.personalhub.shipments

import java.time.Instant

internal data class MailUpdate(val key: String, val received: Instant, val result: ParsedShipment)

internal fun ShipmentsState.ingest(
    updates: List<MailUpdate>,
    unavailableKeys: Set<String>,
    uniqueShop: (String) -> String?,
): ShipmentsState {
    val activeKeys = updates.map { it.key }.toSet()
    val knownKeys = shipments.flatMap { it.events }.flatMap { it.messageKeys }.toSet()
    var state = copy(unavailable = (unavailable + unavailableKeys.intersect(knownKeys)) - activeKeys)
    for (update in updates.sortedWith(compareBy(MailUpdate::received, MailUpdate::key))) {
        state = state.ingestOne(update, uniqueShop)
    }
    return state
}

private fun ShipmentsState.ingestOne(update: MailUpdate, uniqueShop: (String) -> String?): ShipmentsState {
    val (key, received, row) = update
    if (shipments.any { shipment -> shipment.events.any { key in it.messageKeys } }) return this
    if (row.tracking != null && listOf(row.carrier, Carrier.OTHER).any { "${it.name}:${row.tracking}" in deletedTracking }) return this
    val orderCandidates = row.reference?.let { reference ->
        orders.filter { it.reference.equals(reference, true) && it.sender == row.sender }
    }.orEmpty()
    if (orderCandidates.size > 1) return this
    val order = orderCandidates.singleOrNull()
    val matches = shipments.filter { shipment ->
        val matchingCarrier = shipment.carrier in setOf(row.carrier, Carrier.OTHER) || row.carrier == Carrier.OTHER
        matchingCarrier && if (row.tracking != null) row.tracking in shipment.tracking
        else order != null && shipment.orderId == order.id
    }
    if (matches.size > 1 || (matches.isEmpty() && row.tracking == null)) return this
    val previous = matches.singleOrNull()
    val signature = fingerprint(row.sender, row.tracking.orEmpty(), row.reference.orEmpty(), row.status?.name.orEmpty(),
        row.shop.orEmpty(), row.eta?.toString().orEmpty(), row.deadline?.toString().orEmpty(), row.pickupCode.orEmpty(), row.link.orEmpty())
    val shipment = previous ?: Shipment(title = "${row.carrier.label} parcel", carrier = row.carrier)
    val known = shipment.events.find { it.signature == signature }
    val event = ShipmentEvent(date = received, status = row.status, source = row.sender,
        messageKeys = setOf(key), signature = signature, eta = row.eta, deadline = row.deadline)
    val history = if (known == null) shipment.events + event else shipment.events.map {
        if (it.id == known.id) it.copy(messageKeys = it.messageKeys + key) else it
    }
    val newest = known == null && shipment.events.filter { it.source != null }.none { it.date >= received }
    val newOrder = if (order == null && shipment.orderId == null && row.reference != null) {
        ShipmentOrder(title = "Ordine ${row.reference}", reference = row.reference, sender = row.sender)
    } else null
    val status = row.status?.takeIf {
        newest && "status" !in shipment.manualFields &&
            (shipment.status == null || it.ordinal >= shipment.status.ordinal)
    }
    val eta = row.eta?.takeIf { newest && "eta" !in shipment.manualFields }
    val deadline = row.deadline?.takeIf { newest && "deadline" !in shipment.manualFields }
    val next = shipment.copy(
        carrier = if (shipment.carrier == Carrier.OTHER) row.carrier else shipment.carrier,
        tracking = shipment.tracking + listOfNotNull(row.tracking),
        status = status ?: shipment.status,
        statusEventId = event.id.takeIf { status != null && status != shipment.status } ?: shipment.statusEventId,
        orderId = shipment.orderId ?: order?.id ?: newOrder?.id,
        shop = row.shop?.takeIf { newest && "shop" !in shipment.manualFields } ?: shipment.shop,
        eta = eta ?: shipment.eta,
        etaEventId = event.id.takeIf { eta != null } ?: shipment.etaEventId,
        deadline = deadline ?: shipment.deadline,
        deadlineEventId = event.id.takeIf { deadline != null } ?: shipment.deadlineEventId,
        pickupCode = row.pickupCode?.takeIf { newest && "pickupCode" !in shipment.manualFields } ?: shipment.pickupCode,
        link = row.link?.takeIf { newest && "link" !in shipment.manualFields } ?: shipment.link,
        events = history,
    )
    return copy(orders = orders + listOfNotNull(newOrder),
        shipments = shipments.filterNot { it.id == next.id } + next.copy(
            placeId = next.placeId ?: next.shop.takeIf { it.isNotBlank() && newest && "shop" !in next.manualFields }?.let(uniqueShop)
        ))
}
