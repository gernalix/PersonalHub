package com.gernalix.personalhub.shipments

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.gernalix.personalhub.core.hubcontext.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun ShipmentEditor(
    original: Shipment?,
    orders: List<ShipmentOrder>,
    places: List<Choice>,
    busy: Boolean,
    onError: (Exception) -> Unit,
    onOpenOrder: (String) -> Unit,
    onSave: (Shipment) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val initial = remember { original ?: Shipment() }
    var title by rememberSaveable { mutableStateOf(initial.title) }
    var carrier by rememberSaveable { mutableStateOf(initial.carrier) }
    var tracking by rememberSaveable { mutableStateOf(initial.tracking.joinToString("\n")) }
    var status by rememberSaveable { mutableStateOf(initial.status) }
    var shop by rememberSaveable { mutableStateOf(initial.shop) }
    var pickupCode by rememberSaveable { mutableStateOf(initial.pickupCode) }
    var eta by rememberSaveable { mutableStateOf(initial.eta?.displayDate().orEmpty()) }
    var deadline by rememberSaveable { mutableStateOf(initial.deadline?.displayDate().orEmpty()) }
    var link by rememberSaveable { mutableStateOf(initial.link) }
    var notes by rememberSaveable { mutableStateOf(initial.notes) }
    var reminders by rememberSaveable { mutableStateOf(initial.reminders) }
    var placeId by rememberSaveable { mutableStateOf(initial.placeId) }
    var orderId by rememberSaveable { mutableStateOf(initial.orderId) }
    var events by remember { mutableStateOf(initial.events) }
    var showEvent by remember { mutableStateOf(false) }
    var editEvent by remember { mutableStateOf<ShipmentEvent?>(null) }
    var delete by remember { mutableStateOf(false) }

    var editing by rememberSaveable(initial.id) { mutableStateOf(original == null) }

    fun save() {
        try {
            val codes = tracking.split(',', ';', '\n').map(String::trim).filter(String::isNotEmpty)
                .map { requireNotNull(trackingCode(it)) { "Invalid tracking: letters or digits are needed, at least one digit" } }.toSet()
            onSave(initial.copy(title = title.trim(), carrier = carrier, tracking = codes, status = status,
                orderId = orderId, placeId = placeId, shop = shop.trim(), pickupCode = pickupCode.trim(),
                eta = formDate(eta), deadline = formDate(deadline), link = link.trim(), notes = notes.trim(),
                reminders = reminders, events = events))
        } catch (error: IllegalArgumentException) { onError(error) }
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text(if (original == null) "New shipment" else "Shipment details", style = MaterialTheme.typography.headlineSmall)
            if (original != null && !editing) {
                val fields = LocalHubValues.current.index.fields(original.result().ref)
                val savedOrder = orders.firstOrNull { it.id == original.orderId }
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(original.title, style = MaterialTheme.typography.titleLarge)
                    HubValueLine(listOfNotNull(
                        fields.firstOrNull { it.field == "carrier" } ?: HubValue("carrier", original.carrier.label),
                        fields.firstOrNull { it.field == "status" } ?: HubValue("status", stringResource(R.string.shipment_status_unknown)),
                        fields.firstOrNull { it.field == "order" },
                        fields.firstOrNull { it.field == "pickup" },
                    ))
                    HubRecordTags(original.result().ref)
                    HubValueLine(fields.filter { it.captionRes != 0 && !it.field.startsWith("calendar.") &&
                        it.field !in setOf("shipment.history", "shipment.origin") } +
                        listOfNotNull(savedOrder?.let { LocalHubValues.current.index.field(it.ref(), "shipment.sender") }))
                    HubValueDetails(fields.filter { it.field.startsWith("calendar.") })
                    if (original.shop.isNotBlank() && fields.none { it.field == "pickup" && it.label == original.shop }) {
                        ShipmentInfo(R.string.shipment_pickup, original.shop)
                    }
                    if (original.tracking.isNotEmpty()) ShipmentInfo(R.string.shipment_tracking, original.tracking.joinToString(", "))
                    if (original.pickupCode.isNotBlank()) ShipmentInfo(R.string.shipment_code, original.pickupCode)
                    if (original.notes.isNotBlank()) Text(original.notes, style = MaterialTheme.typography.bodyMedium)
                    ShipmentActions {
                        Button(onClick = { editing = true }) { Text(stringResource(R.string.shipment_edit)) }
                        savedOrder?.let { order ->
                            OutlinedButton(onClick = { onOpenOrder(order.id) }) { Text(stringResource(R.string.shipment_open_order)) }
                        }
                    }
                    ShipmentActions {
                        if (original.placeId != null && places.any { it.id == original.placeId }) {
                            TextButton(onClick = { context.openModule("places", "placeId" to original.placeId) }) {
                                Text(stringResource(R.string.shipment_point))
                            }
                        }
                        (safeTrackingLink(original.link) ?: original.carrier.website)?.let { safe ->
                            TextButton(onClick = {
                                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                                catch (_: android.content.ActivityNotFoundException) { onError(IllegalArgumentException("No browser available")) }
                            }) { Text(stringResource(R.string.shipment_track)) }
                        }
                    }
                }
            } else ShipmentActions {
                Button(onClick = ::save, enabled = !busy) { Text("Save shipment") }
                if (original != null) OutlinedButton(onClick = { delete = true }, enabled = !busy) { Text("Delete shipment") }
            }
        }
        if (editing) {
            item { ShipmentField("Shipment name", title, limit = 160) { title = it } }
            item { ChoiceMenu(stringResource(R.string.shipment_carrier), carrier.label, Carrier.entries.map { it to it.label }) { carrier = it } }
            item { ShipmentField("Tracking codes (one per line)", tracking, limit = 800, multiline = true) { tracking = it } }
            item { StatusMenu(status) { status = it } }
            item {
                ChoiceMenu(stringResource(R.string.shipment_order), orders.find { it.id == orderId }?.title ?: "None",
                    listOf(null to "None") + orders.map { it.id to it.title }) { orderId = it }
                original?.orderId?.takeIf { it == orderId && orders.any { order -> order.id == it } }?.let { savedOrder ->
                    TextButton(onClick = { onOpenOrder(savedOrder) }) { Text("Open order") }
                }
            }
            item { ShipmentField("Estimated delivery (DD/MM/YYYY)", eta, limit = 10) { eta = it } }
            item { ShipmentField("Pickup deadline (DD/MM/YYYY)", deadline, limit = 10) { deadline = it } }
            item { ShipmentField("Pickup point name and address", shop, limit = 220) { shop = it } }
            item {
                PlacePicker(places, placeId) { placeId = it }
                ShipmentActions {
                    if (places.any { it.id == placeId }) OutlinedButton(onClick = {
                        context.openModule("places", "placeId" to requireNotNull(placeId))
                    }) { Text("Open place") }
                    OutlinedButton(onClick = { context.openModule("places") }) { Text("Create in Places") }
                }
            }
            item { ShipmentField("Pickup code", pickupCode, limit = 80) { pickupCode = it } }
            item {
                ShipmentField("HTTPS Tracking Links", link, limit = 1024) { link = it }
                (safeTrackingLink(link) ?: carrier.website)?.let { safe ->
                    TextButton(onClick = {
                        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                        catch (_: android.content.ActivityNotFoundException) { onError(IllegalArgumentException("No browser available")) }
                    }) { Text("Open ${java.net.URI(safe).host}") }
                }
            }
            item { ShipmentField("Notes", notes, limit = 4000, multiline = true) { notes = it } }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Reminders")
                    Switch(checked = reminders, onCheckedChange = { reminders = it })
                }
            }
        }
        item {
            Text(stringResource(R.string.shipment_history), style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { editing = true; editEvent = null; showEvent = true }) { Text(stringResource(R.string.shipment_new_event)) }
        }
        items(events.sortedByDescending { it.date }, key = { it.id }) { event ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(event.date.atZone(displayZone).format(eventDateTime), style = MaterialTheme.typography.labelMedium)
                HubValueLine(listOfNotNull(event.status?.previousState(), event.origin(stringResource(R.string.shipment_manual))))
                if (event.note.isNotBlank()) Text(event.note)
                event.eta?.let { Text("Estimated delivery ${it.displayDate()}") }
                event.deadline?.let { Text("Pick up by ${it.displayDate()}") }
                if (editing) ShipmentActions {
                    if (event.status != null && event.status != status) TextButton(onClick = { status = event.status }) { Text("Use this status") }
                    if (event.source == null && event.id != initial.statusEventId) {
                        TextButton(onClick = { editEvent = event; showEvent = true }) { Text("Edit Event") }
                        TextButton(onClick = { events = events - event }) { Text("Remove event") }
                    }
                }
            }
        }
    }
    if (delete) ConfirmDeletion("Delete this shipment and its events?", { delete = false }, onDelete)
    if (showEvent) EventEditor(editEvent, { showEvent = false }) { event ->
        events = events.filterNot { it.id == event.id } + event
        showEvent = false
    }
}

@Composable
private fun ShipmentInfo(label: Int, text: String) {
    Column {
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun PlacePicker(places: List<Choice>, selected: String?, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val label = places.find { it.id == selected }?.label ?: if (selected == null) "None" else "Place unavailable"
    OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) { Text("Linked place · $label") }
    if (expanded) AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text("Associate existing location") },
        text = {
            Column {
                ShipmentField("Find a place", search, limit = 120) { search = it }
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    item { TextButton(onClick = { onSelect(null); expanded = false }) { Text("No places") } }
                    items(places.filter { it.label.contains(search, ignoreCase = true) }, key = { it.id }) { place ->
                        TextButton(onClick = { onSelect(place.id); expanded = false }) { Text(place.label) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { expanded = false }) { Text("Close") } },
    )
}

@Composable
private fun EventEditor(original: ShipmentEvent?, onDismiss: () -> Unit, onSave: (ShipmentEvent) -> Unit) {
    val initial = remember { original ?: ShipmentEvent(date = Instant.now(), status = null) }
    var date by rememberSaveable { mutableStateOf(initial.date.atZone(displayZone).toLocalDate().displayDate()) }
    var status by rememberSaveable { mutableStateOf(initial.status) }
    var note by rememberSaveable { mutableStateOf(initial.note) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (original == null) "Add Event" else "Edit Event") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ShipmentField("Event date (DD/MM/YYYY)", date, limit = 10) { date = it }
                StatusMenu(status) { status = it }
                ShipmentField("Event Note", note, limit = 600, multiline = true) { note = it }
                if (error) Text("Enter a date and either a status or a note", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(onClick = {
                val parsed = parseShipmentDate(date)
                if (parsed == null || (status == null && note.isBlank())) error = true
                else {
                    val originalDay = initial.date.atZone(displayZone).toLocalDate()
                    onSave(initial.copy(date = if (parsed == originalDay) initial.date else parsed.atStartOfDay(displayZone).toInstant(),
                        status = status, note = note.trim()))
                }
            }) { Text("Event Confirmation") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun OrderEditor(
    original: ShipmentOrder?,
    shipments: List<Shipment>,
    catalog: ShipmentCatalog,
    search: String,
    onSearch: (String) -> Unit,
    busy: Boolean,
    onError: (Exception) -> Unit,
    onShipment: (String) -> Unit,
    onSave: (ShipmentOrder) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val initial = remember { original ?: ShipmentOrder(title = "") }
    var title by rememberSaveable { mutableStateOf(initial.title) }
    var reference by rememberSaveable { mutableStateOf(initial.reference) }
    var sender by rememberSaveable { mutableStateOf(initial.sender.orEmpty()) }
    var payments by rememberSaveable { mutableStateOf(ArrayList(initial.payments)) }
    var products by rememberSaveable { mutableStateOf(ArrayList(initial.products)) }
    var section by rememberSaveable { mutableStateOf("payments") }
    var delete by remember { mutableStateOf(false) }
    fun save() {
        try {
            require(title.isNotBlank()) { "Enter a name for the order" }
            require(reference.isBlank() || orderReference(reference) != null) { "The reference may contain letters, numbers, points, indents and underscores" }
            val email = sender.trim().takeIf(String::isNotBlank)?.let {
                requireNotNull(mailbox(it)) { "Enter a valid sender email address" }
            }
            onSave(initial.copy(title = title.trim(), reference = reference.trim(), sender = email,
                payments = payments.toSet(), products = products.toSet()))
        } catch (error: IllegalArgumentException) { onError(error) }
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Text(if (original == null) "New order" else "Order details", style = MaterialTheme.typography.headlineSmall)
            original?.let {
                HubDescribedValue(it.field(), style = MaterialTheme.typography.titleMedium)
                HubRelatedFields(it.ref(), expanded = true)
                HubRecordTags(it.ref())
            }
            ShipmentActions {
                Button(onClick = ::save, enabled = !busy) { Text("Save order") }
                if (original != null) OutlinedButton(onClick = { delete = true }, enabled = !busy) { Text("Delete order") }
            }
        }
        item { ShipmentField("Order name", title, limit = 160) { title = it } }
        item { ShipmentField("Order Reference", reference, limit = 80) { reference = it } }
        item { ShipmentField("Sender Email for Gmail Match", sender, limit = 254) { sender = it } }
        item {
            if (shipments.isNotEmpty()) Text("Associated shipments", style = MaterialTheme.typography.titleMedium)
            shipments.forEach { row -> TextButton(onClick = { onShipment(row.id) }) { Text(row.title) } }
        }
        item {
            Text("Finance links", style = MaterialTheme.typography.titleMedium)
            ShipmentActions {
                FilterChip(selected = section == "payments", onClick = { section = "payments" }, label = { Text(stringResource(R.string.shipment_payments, payments.size)) })
                FilterChip(selected = section == "products", onClick = { section = "products" }, label = { Text(stringResource(R.string.shipment_items, products.size)) })
            }
            ShipmentField("Search by transaction name, notes, or amount", search, limit = 120, onChange = onSearch)
        }
        val showingPayments = section == "payments"
        val choices = if (showingPayments) catalog.payments else catalog.products
        val chosen = if (showingPayments) payments else products
        fun toggle(id: String) {
            val next = ArrayList(if (id in chosen) chosen - id else chosen + id)
            if (showingPayments) payments = next else products = next
        }
        val resolved = choices.associateBy { it.id }
        items(chosen.filterNot(resolved::containsKey), key = { it }) { id ->
            TextButton(onClick = { toggle(id) }) { Text("Remove Link Out of Results") }
        }
        items(choices.sortedByDescending { it.id in chosen }, key = { it.id }) { choice ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = choice.id in chosen, onCheckedChange = { toggle(choice.id) })
                Text(choice.label, modifier = Modifier.weight(1f))
                if (choice.id in chosen) TextButton(onClick = {
                    context.openModule("soldi", "transactionUuid" to (choice.parent ?: choice.id))
                }) { Text("Open in Finance") }
            }
        }
    }
    if (delete) ConfirmDeletion("Delete the order? The associated shipments remain in the archive.", { delete = false }, onDelete)
}

private val displayZone = ZoneId.of("Europe/Copenhagen")
private val eventDateTime = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm")

private fun formDate(value: String) = if (value.isBlank()) null else
    requireNotNull(parseShipmentDate(value)) { "Enter a valid date in DD/MM/YYYY format" }

@Composable
private fun StatusMenu(status: ShipmentStatus?, onSelect: (ShipmentStatus?) -> Unit) =
    ChoiceMenu(stringResource(R.string.shipment_status), status?.label ?: stringResource(R.string.shipment_status_unknown), listOf(null to stringResource(R.string.shipment_status_unknown)) +
        ShipmentStatus.entries.map { it to it.label }, onSelect)

@Composable
private fun <T> ChoiceMenu(label: String, current: String, rows: List<Pair<T, String>>, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("$label · $current") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            rows.forEach { (value, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = { onSelect(value); open = false })
            }
        }
    }
}

@Composable
internal fun ShipmentField(label: String, value: String, limit: Int, multiline: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(value, { onChange(it.take(limit)) }, label = { Text(label) }, singleLine = !multiline,
        minLines = if (multiline) 2 else 1, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun ConfirmDeletion(question: String, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(question) },
        confirmButton = { Button(onClick = { onDismiss(); onDelete() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
