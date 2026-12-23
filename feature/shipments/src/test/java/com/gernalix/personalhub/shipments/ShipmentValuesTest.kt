package com.gernalix.personalhub.shipments

import com.gernalix.personalhub.core.hubcontext.*
import org.junit.Assert.*
import org.junit.Test

class ShipmentValuesTest {
    @Test fun sameTitleOrEmailDoesNotJoinOrdersAndPickupStaysDistinctFromSeller() {
        val order = ShipmentOrder("first", "Kitchen", sender = "dispatch@example.org")
        val other = order.copy(id = "other")
        val a = Shipment("a", "Cups", Carrier.GLS, orderId = order.id, placeId = "shop1", shop = "Store", status = ShipmentStatus.PICKUP)
        val b = a.copy(id = "b", title = "Plates")
        val c = a.copy(id = "c", orderId = other.id, placeId = "shop2")
        val plain = a.copy(id = "d", placeId = null, orderId = null, carrier = Carrier.OTHER)
        val index = HubValueBuilder().apply {
            loadShipmentValues(ShipmentsState(listOf(a, b, c, plain), listOf(order, other)),
                listOf(Choice("shop1", "Store"), Choice("shop2", "Store")))
        }.build()
        assertEquals(listOf("a", "b"), index.matches(order.field().key).map { it.ref.canonicalId })
        assertFalse(index.repeated(other.field()))
        assertEquals(2, index.matches(index.field(a.result().ref, "pickup")!!.key).size)
        assertEquals(3, index.matches(index.field(a.result().ref, "carrier")!!.key).size)
        assertEquals(4, index.matches(index.field(a.result().ref, "status")!!.key).size)
        assertNull(index.field(plain.result().ref, "carrier"))
        assertNull(index.field(plain.result().ref, "pickup")!!.ref)
        assertTrue(index.fields(a.result().ref).none { it.label == order.sender || it.field == "seller" })
    }

    @Test fun detailShowsTypedHistoryDatesSenderAndSiteWithoutEquatingShipmentsToOrders() {
        val date = java.time.LocalDate.of(2026, 12, 21)
        val orders = listOf(ShipmentOrder("one", "Cups", sender = "dispatch@example.org"),
            ShipmentOrder("two", "Tea", sender = "dispatch@example.org"))
        val past = ShipmentEvent(date = java.time.Instant.EPOCH, status = ShipmentStatus.ARRIVING)
        val a = Shipment("a", "Cups", Carrier.GLS, orderId = "one", status = ShipmentStatus.PICKUP,
            eta = date, deadline = date.plusDays(2), link = "https://www.gls.dk/track?code=111",
            events = listOf(past, past.copy(id = "copy")))
        val b = a.copy(id = "b", title = "Tea", orderId = "two", deadline = date, link = "https://gls.dk/track?code=222")
        val c = a.copy(id = "c", orderId = null, link = "http://gls.dk", eta = null, deadline = null,
            reminders = false, events = emptyList(), status = ShipmentStatus.ARRIVING)
        val index = HubValueBuilder().apply {
            loadShipmentValues(ShipmentsState(listOf(a,b,c), orders), emptyList())
        }.build()
        for (field in listOf("shipment.eta","shipment.history","shipment.domain","shipment.origin","shipment.notifications")) {
            val value = checkNotNull(index.field(a.result().ref, field))
            assertEquals(field, setOf("a","b"), index.matches(value.key).map { it.ref.canonicalId }.toSet())
        }
        assertNull(index.field(c.result().ref, "shipment.domain"))
        assertFalse(index.repeated(index.field(b.result().ref,"shipment.deadline")))
        assertFalse(index.repeated(index.field(c.result().ref,"status")))
        val sender = checkNotNull(index.field(orders[0].ref(), "shipment.sender"))
        assertEquals(orders.map { it.ref() }, index.matches(sender.key).map { it.ref })
        assertEquals("gls.dk", index.field(a.result().ref, "shipment.domain")!!.label)
    }
}
