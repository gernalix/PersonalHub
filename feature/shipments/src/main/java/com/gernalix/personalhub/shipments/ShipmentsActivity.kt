package com.gernalix.personalhub.shipments

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.ui.HubTheme
import com.gernalix.personalhub.core.hubcontext.*
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShipmentsActivity : ComponentActivity() {
    private var request by mutableStateOf<Uri?>(null)
    private var resumed by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        request = intent.shipmentRequest()
        setContent {
            HubTheme {
                Surface(Modifier.fillMaxSize()) { ShipmentsScreen(request, resumed, ::finish) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        request = intent.shipmentRequest()
    }

    private fun Intent.shipmentRequest(): Uri? =
        data?.takeIf { component?.className == ShipmentsActivity::class.java.name }

    override fun onResume() {
        super.onResume()
        resumed++
    }
}

@Composable
private fun ShipmentsScreen(request: Uri?, resumed: Int, finish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { ShipmentStore(context.applicationContext) }
    var state by remember { mutableStateOf<ShipmentsState?>(null) }
    var places by remember { mutableStateOf(emptyList<Choice>()) }
    var catalog by remember { mutableStateOf(ShipmentCatalog()) }
    var profile by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf("shipments") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf<ShipmentStatus?>(null) }
    var includeUnknown by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var permissions by remember { mutableStateOf(HubNotificationPlatform.canPost(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissions = it
        if (it) scope.launch { withContext(Dispatchers.IO) { ShipmentAlarms.reconcile(context) } }
    }
    fun report(error: Throwable) {
        notice = if (error is IllegalArgumentException || error is IllegalStateException) {
            error.message?.takeUnless { it.startsWith("Check failed") || it.startsWith("Required value") } ?: "Operation not available"
        } else "Could not access the Shipments archive"
    }
    fun back() {
        notice = null
        when (page) {
            "orders" -> { page = "shipments"; selected = null }
            "order" -> { page = "orders"; selected = null }
            "shipments" -> finish()
            else -> { page = "shipments"; selected = null }
        }
    }
    LaunchedEffect(resumed) {
        try {
            val (active, data) = withContext(Dispatchers.IO) {
                DatabaseGate.access { DatabaseProfiles.activeProfileId(context) to store.read() }
            }
            if (profile != null && profile != active) { page = "shipments"; selected = null }
            profile = active
            state = data
            permissions = HubNotificationPlatform.canPost(context)
            withContext(Dispatchers.IO) { ShipmentAlarms.reconcile(context, active) }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            report(error)
        }
    }
    LaunchedEffect(request, profile) {
        val uri = request ?: return@LaunchedEffect
        val active = profile ?: return@LaunchedEffect
        if (uri.scheme == "personalhub-shipment" && uri.pathSegments.size == 2 && uri.pathSegments[0] == active) {
            when (uri.host) {
                "open" -> page = "shipment"
                "order" -> page = "order"
                else -> return@LaunchedEffect
            }
            selected = uri.pathSegments[1]
        }
    }
    LaunchedEffect(resumed, query, page, selected) {
        try {
            when (page) {
                "shipment" -> places = withContext(Dispatchers.IO) { store.places() }
                "order" -> {
                    val order = state?.orders?.find { it.id == selected }
                    catalog = withContext(Dispatchers.IO) { store.financeChoices(query, order) }
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            report(error)
        }
    }
    fun mutate(destination: String? = null, change: (ShipmentsState) -> ShipmentsState) {
        val active = profile ?: return
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                state = withContext(Dispatchers.IO) { store.update(active, change) }
                if (destination != null) {
                    page = destination
                    selected = null
                }
                withContext(Dispatchers.IO) { ShipmentAlarms.reconcile(context, active) }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                report(error)
            } finally {
                busy = false
            }
        }
    }
    BackHandler(enabled = page != "shipments" || busy) { if (!busy) back() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 14.dp)) {
        TextButton(onClick = ::back, enabled = !busy) { Text("Back") }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 4.dp)) }
        val data = state
        if (data == null) {
            Text(if (notice == null) "Loading shipments…" else "Archive not available")
            return@Column
        }
        HubValueHost(revision = data, load = { loadShipmentValues(data, store.places(), it::getString) }, onOpen = { ref ->
            if (ref.moduleId == "shipments" && ref.entityKind in setOf("shipment", "order")) {
                selected = ref.canonicalId
                if (ref.entityKind == "order") query = ""
                page = ref.entityKind
                true
            } else false
        }) {
            when (page) {
                "shipments" -> {
                    Text("Shipments", style = MaterialTheme.typography.headlineSmall)
                    ShipmentActions {
                        Button(onClick = { selected = null; page = "shipment" }) { Text("New shipment") }
                        OutlinedButton(onClick = { page = "orders" }) { Text("Orders") }
                        OutlinedButton(onClick = { page = "packs" }) { Text("Parser Pack") }
                    }
                    if (!permissions && Build.VERSION.SDK_INT >= 33) TextButton(
                        onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    ) { Text("Enable reminders") }
                    ShipmentActions {
                        FilterChip(selected = filter == null && !includeUnknown, onClick = { filter = null; includeUnknown = false }, label = { Text("All") })
                        ShipmentStatus.entries.forEach { status ->
                            FilterChip(selected = status == filter, onClick = { filter = status; includeUnknown = false },
                                label = { Text(when (status) { ShipmentStatus.DELIVERED -> "Delivered"; ShipmentStatus.RETURNED -> "Returned"; else -> status.label }) })
                        }
                        FilterChip(selected = includeUnknown, onClick = { filter = null; includeUnknown = true }, label = { Text("No status") })
                    }
                    val rows = data.shipments.asReversed().filter { if (includeUnknown) it.status == null else filter == null || it.status == filter }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (rows.isEmpty()) item { Text("No shipment for this filter") }
                        items(rows, key = { it.id }) { row ->
                            Card(onClick = { selected = row.id; page = "shipment" }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(row.title, style = MaterialTheme.typography.titleMedium)
                                    val scope = LocalHubValues.current
                                    val fields = scope.index.fields(row.result().ref)
                                    com.gernalix.personalhub.core.ui.HubFieldFlow {
                                        HubDescribedValue(fields.firstOrNull { it.field == "carrier" } ?: HubValue("carrier", row.carrier.label))
                                        HubDescribedValue(fields.firstOrNull { it.field == "status" } ?: HubValue("status",
                                            row.status?.label ?: stringResource(R.string.shipment_status_unknown)))
                                    }
                                    HubRecordTags(row.result().ref)
                                    val due = when {
                                        row.status == ShipmentStatus.PICKUP -> "shipment.deadline"
                                        row.status?.closed != true -> "shipment.eta"
                                        else -> null
                                    }
                                    fields.firstOrNull { it.field == due }?.let { HubDescribedValue(it) }
                                    HubValueDetails(fields.filter { !it.personalTag && it.field != due &&
                                        it.field !in setOf("carrier", "status") })
                                    if (row.tracking.isNotEmpty()) Text(row.tracking.joinToString(", "))
                                }
                            }
                        }
                    }
                }
                "shipment" -> key(selected) {
                    val current = data.shipments.find { it.id == selected }
                    val original = remember { current }
                    if (selected != null && current == null) Text("Shipment not available")
                    else ShipmentEditor(original, data.orders, places, busy, ::report,
                        onOpenOrder = { selected = it; query = ""; page = "order" }, onSave = { row ->
                        mutate("shipments") {
                            require(row.placeId == original?.placeId || row.placeId == null || store.placeExists(row.placeId)) { "Place unavailable" }
                            it.saveShipment(row, original, java.time.Instant.now())
                        }
                    }, onDelete = { mutate("shipments") { it.deleteShipment(requireNotNull(selected)) } })
                }
                "orders" -> {
                    Text("Orders", style = MaterialTheme.typography.headlineSmall)
                    Button(onClick = { selected = null; query = ""; page = "order" }) { Text("New order") }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (data.orders.isEmpty()) item { Text("No orders") }
                        items(data.orders.asReversed(), key = { it.id }) { order ->
                            Card(onClick = { selected = order.id; query = ""; page = "order" }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    HubDescribedValue(order.field(), style = MaterialTheme.typography.titleMedium)
                                    HubRelatedFields(order.ref(), expanded = true)
                                    HubRecordTags(order.ref())
                                    Text("${data.shipments.count { it.orderId == order.id }} parcels · ${order.payments.size} transactions")
                                }
                            }
                        }
                    }
                }
                "order" -> key(selected) {
                    val currentOrder = data.orders.find { it.id == selected }
                    val original = remember { currentOrder }
                    if (selected != null && currentOrder == null) Text("Order not available")
                    else OrderEditor(original, data.shipments.filter { it.orderId == selected && selected != null },
                        catalog, query, { query = it }, busy, ::report,
                        onShipment = { selected = it; page = "shipment" },
                        onSave = { row ->
                            mutate("orders") { current ->
                                require(current.orders.find { it.id == row.id } == original) { "Updated order. Open the tab." }
                                require(row.sender == null || row.reference.isBlank() || current.orders.none {
                                    it.id != row.id && it.sender == row.sender && it.reference.equals(row.reference, true)
                                }) { "There is already an order with this reference and sender" }
                                require(row.payments.size <= 100 && row.products.size <= 100) { "Maximum 100 transactions and 100 products per order" }
                                require((row.payments - original?.payments.orEmpty()).all { store.linkExists("finance_transactions", it) } &&
                                    (row.products - original?.products.orEmpty()).all { store.linkExists("finance_line_items", it) }) { "Finance link unavailable" }
                                current.copy(orders = current.orders.filterNot { it.id == row.id } + row)
                            }
                        },
                        onDelete = { mutate("orders") { it.deleteOrder(requireNotNull(selected)) } })
                }
                "packs" -> ParserPacksScreen(data.packs, busy, ::report,
                    onActivate = { pack -> mutate { it.activate(pack) } },
                    onRemove = { pack -> mutate { it.copy(packs = it.packs - pack) } })
            }
        }
    }
}

@Composable
internal fun ShipmentActions(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

internal fun android.content.Context.openModule(module: String, vararg params: Pair<String, String>) {
    startActivity(Intent(Intent.ACTION_VIEW, HubDeepLinkContract.moduleUri(module, *params)).setPackage(packageName))
}
