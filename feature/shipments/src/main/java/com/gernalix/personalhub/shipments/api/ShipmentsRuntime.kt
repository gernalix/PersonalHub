package com.gernalix.personalhub.shipments.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.gernalix.personalhub.shipments.ShipmentsActivity
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.shipments.Carrier
import com.gernalix.personalhub.shipments.MailUpdate
import com.gernalix.personalhub.core.alerts.UnifiedAlertSource
import com.gernalix.personalhub.core.alerts.UnifiedAlertsRoute
import com.gernalix.personalhub.shipments.ShipmentAlarms
import com.gernalix.personalhub.shipments.ShipmentMail
import com.gernalix.personalhub.shipments.ShipmentStore
import com.gernalix.personalhub.shipments.fingerprint
import com.gernalix.personalhub.shipments.ingest
import com.gernalix.personalhub.shipments.parseShipment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant

object ShipmentsRuntime {
    fun alerts() = UnifiedAlertSource(
        UnifiedAlertsRoute.Filter.SHIPMENTS,
        { Intent(it, ShipmentsActivity::class.java) },
        ShipmentAlarms::upcoming,
    )

    fun beginGmailImport(context: Context, profile: String, account: String) = ShipmentMailImport(context, profile, account)

    fun transactionLinks(context: Context, uuid: String): List<Pair<String, Intent>> = DatabaseGate.access {
        val profile = DatabaseProfiles.activeProfileId(context)
        ShipmentStore(context).ordersForTransaction(uuid).map { order ->
            order.title to Intent(context, ShipmentsActivity::class.java).setData(
                Uri.Builder().scheme("personalhub-shipment").authority("order").appendPath(profile).appendPath(order.id).build(),
            )
        }
    }

    suspend fun restore(context: Context) = withContext(Dispatchers.IO) { ShipmentAlarms.reconcile(context) }

    suspend fun retire(context: Context) = withContext(Dispatchers.IO) { ShipmentAlarms.retire(context) }
}

/** Parses full messages in memory, then retains only classified fields through the Gmail cursor commit. */
class ShipmentMailImport internal constructor(
    private val context: Context,
    private val profile: String,
    private val account: String,
) {
    private val store = ShipmentStore(context)
    private val packs = DatabaseGate.access {
        check(DatabaseProfiles.activeProfileId(context) == profile)
        store.read().packs.sortedBy { it.id }
    }
    private val updates = mutableListOf<MailUpdate>()
    val sourceRevision: String = fingerprint("shipment-email-v1", *packs.map { it.encode().toString() }.toTypedArray())
    val senderDomains: Set<String> = (Carrier.entries.flatMap { it.domains } + packs.flatMap { it.senders }
        .map { it.substringAfter('@') }).toSet()

    fun accept(id: String, from: String, subject: String, plain: String, authenticatedDomain: String?, received: Instant, parcel: JSONObject?) {
        val parsed = parseShipment(ShipmentMail(from, subject, plain, authenticatedDomain, received, parcel), packs) ?: return
        updates += MailUpdate(fingerprint(account, id), received, parsed)
    }

    fun commit(unavailableIds: Set<String>) {
        store.update(profile) { current ->
            check(current.packs.sortedBy { it.id } == packs) { "Parser Packs changed. Sync Gmail again." }
            val shopCatalog by lazy { store.places() }
            current.ingest(updates, unavailableIds.map { fingerprint(account, it) }.toSet()) { name ->
                shopCatalog.singleOrNull { it.label.equals(name, true) }?.id
            }
        }
    }

    fun afterCommit() {
        ShipmentAlarms.reconcile(context, expectedProfile = profile)
    }
}
