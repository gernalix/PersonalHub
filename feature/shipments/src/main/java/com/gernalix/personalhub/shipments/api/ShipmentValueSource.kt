package com.gernalix.personalhub.shipments.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.shipments.ShipmentStore
import com.gernalix.personalhub.shipments.ShipmentsActivity
import com.gernalix.personalhub.shipments.result

object ShipmentValueSource : HubValueSource {
    override fun dated(context: Context, profile: String, start: Long, end: Long, limit: Int) =
        ShipmentStore(context).read().shipments.asSequence().map { it.result() }
            .filter { it.at?.let { at -> at in start until end } == true }.take(limit).toList()

    override fun contribute(context: Context, profile: String, targets: Set<HubEntityRef>, index: HubValueBuilder) {
        if (targets.none { it.moduleId == "places" || it.moduleId == "soldi" }) return
        val data = ShipmentStore(context).read()
        val orders = data.orders.associateBy { it.id }
        for (shipment in data.shipments) {
            val row = shipment.result()
            shipment.placeId?.let { HubEntityRef("places", "place", it) }?.takeIf(targets::contains)?.let { index.link(it, row) }
            val order = orders[shipment.orderId] ?: continue
            order.payments.map { HubEntityRef("soldi", "transaction", it) }.filter(targets::contains).forEach { index.link(it, row) }
            order.products.map { HubEntityRef("soldi", "line_item", it) }.filter(targets::contains).forEach { index.link(it, row) }
        }
    }

    override fun intent(context: Context, profile: String, ref: HubEntityRef): Intent? =
        if (ref.moduleId == "shipments" && ref.entityKind == "shipment")
            Intent(context, ShipmentsActivity::class.java).setData(
                Uri.Builder().scheme("personalhub-shipment").authority("open").appendPath(profile).appendPath(ref.canonicalId).build(),
            )
        else null
}
