package com.gernalix.personalhub.soldi

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.contracts.database.HubEntitySummary
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import com.gernalix.personalhub.core.hubcontext.HubFacetPickerDialog
import com.gernalix.personalhub.core.hubcontext.HubFacetChips
import com.gernalix.personalhub.core.hubcontext.SharedTagEngine
import com.gernalix.personalhub.core.ui.photo.rememberHubPhotoPicker
import com.gernalix.personalhub.core.ui.photo.HubSquarePhotoThumbnail
import com.gernalix.personalhub.core.ui.photo.HubPhoto
import com.gernalix.personalhub.core.ui.SinceWhenCreationControl
import com.gernalix.personalhub.soldi.receipt.ReceiptOcrProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.time.Instant
import java.time.LocalDate
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun TransactionEditorV2(
    state: SoldiEditor.Transaction,
    accounts: List<FinanceAccount>,
    people: List<PersonChoice>,
    places: List<PlaceChoice>,
    tags: List<String>,
    existingAttachments: List<FinanceAttachment>,
    ownedItems: List<FinanceOwnedItem>,
    onBack: () -> Unit,
    onChange: (SoldiEditor.Transaction) -> Unit,
    onSwitchToTransfer: () -> Unit,
    onRequestNotifications: () -> Unit,
    onDeleteAttachment: (FinanceAttachment) -> Unit,
    onTrackOwnedItem: (String) -> Unit,
    onRemoveOwnedItem: (FinanceOwnedItem) -> Unit,
    saving: Boolean,
    onSave: (TransactionDraft, RecurrenceDraft?, List<AttachmentDraft>, Boolean, Boolean, String?) -> Unit,
) = key(state.session) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingAttachments by remember { mutableStateOf<List<AttachmentDraft>>(emptyList()) }
    var linkText by remember { mutableStateOf("") }
    var recurring by remember { mutableStateOf(false) }
    var lastBusinessDay by remember { mutableStateOf(false) }
    var recurrenceDayOverride by remember { mutableStateOf<Int?>(null) }
    val recurrenceDay = recurrenceDayOverride ?: localDate(state.draft.occurredAt).dayOfMonth
    var recurrenceReminderDays by remember { mutableStateOf<Int?>(null) }
    var facetPickerOpen by remember { mutableStateOf(false) }
    var selectedFacets by remember { mutableStateOf<List<HubEntitySummary>>(emptyList()) }
    val addedAt = remember { System.currentTimeMillis() }
    var createSinceWhen by remember { mutableStateOf(false) }
    var sinceWhenSourceId by remember { mutableStateOf("transaction_date") }
    var ownedItemName by remember { mutableStateOf(state.draft.title) }
    var photoTarget by remember { mutableStateOf<String?>(null) }
    var previewPhoto by remember { mutableStateOf<HubPhoto?>(null) }
    val currentState by rememberUpdatedState(state)
    val retainedPhotos by produceState<Map<String, Boolean>>(emptyMap(), existingAttachments) {
        value = withContext(Dispatchers.IO) {
            val db = com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context).openHelper.readableDatabase
            existingAttachments.filter { it.isDisplayPhoto() }.associate { attachment ->
                attachment.id to com.gernalix.personalhub.core.database.FinanceAttachmentBackup.hasSaved(db, attachment.id, attachment.uri)
            }
        }
    }
    val pickProductPhoto = rememberHubPhotoPicker(arrayOf("image/*"), onCancelled = { photoTarget = null }) { selected ->
        val target = photoTarget
        val current = currentState
        if (target != null) onChange(current.copy(draft = current.draft.copy(lineItems = current.draft.lineItems.map { line ->
            if (line.uuid == target) line.copy(photo = AttachmentDraft("PHOTO_URI", selected.reference, selected.displayName, selected.mimeType), removePhoto = false) else line
        })))
        photoTarget = null
    }

    LaunchedEffect(Unit) {
        val refs = buildSet {
            addAll(state.draft.contextRefs)
            state.draft.transactionUuid?.let { uuid ->
                addAll(HubContextRuntime.linked(HubEntityRef("soldi", "transaction", uuid)).map { it.ref }.filter { it.moduleId != "tags" })
            }
            state.draft.personId?.let { id -> people.firstOrNull { it.id == id }?.publicId?.let { add(HubEntityRef("people", "person", it)) } }
            state.draft.placeId?.let { add(HubEntityRef("places", "place", it)) }
        }
        val resolved = HubContextRuntime.summaries(refs).values.toMutableList()
        state.draft.tags.split(',').map(String::trim).filter(String::isNotEmpty).forEach { name ->
            HubContextRuntime.tags().search(HubTagNamespaces.SOLDI, name, 10)
                .firstOrNull { it.name.equals(name, true) }
                ?.let { tag -> resolved += HubEntitySummary(HubEntityRef("tags", "tag", tag.id), tag.name, tag.namespace, attributes = mapOf("icon" to (tag.icon ?: "🏷"))) }
        }
        selectedFacets = resolved.distinctBy { it.ref }
    }

    val pickDocument = rememberHubPhotoPicker(arrayOf("image/*", "application/pdf")) { selected ->
        pendingAttachments = pendingAttachments + AttachmentDraft(
            kind = if (selected.mimeType?.startsWith("image/", ignoreCase = true) == true) "PHOTO_URI" else "URI",
            uri = selected.reference,
            title = selected.displayName,
            mimeType = selected.mimeType,
        )
    }

    fun recurrenceDraft(): RecurrenceDraft? {
        if (!recurring) return null
        val accountId = state.draft.accountId ?: return null
        return RecurrenceDraft(
            title = state.draft.title,
            amount = state.draft.amount,
            currency = state.draft.currency,
            accountId = accountId,
            personId = state.draft.personId,
            chain = state.draft.chain,
            placeId = state.draft.placeId,
            notes = state.draft.notes,
            tags = state.draft.tags,
            dayOfMonth = if (lastBusinessDay) null else recurrenceDay,
            lastBusinessDay = lastBusinessDay,
            startDate = localDate(state.draft.occurredAt).toString(),
            reminderDaysBefore = recurrenceReminderDays,
            kind = if (state.kind == EntryKind.EXPENSE) "EXPENSE" else "INCOME",
            category = state.draft.category,
        )
    }

    val valid = state.draft.title.isNotBlank() && state.draft.amount.isNotBlank() && state.draft.accountId != null

    Column(Modifier.fillMaxSize().testTag("soldi-transaction-editor")) {
        EditorHeader(if (state.draft.id == null) "Add transaction" else "Edit transaction", onBack)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(
                selected = state.kind == EntryKind.EXPENSE,
                onClick = { onChange(state.copy(kind = EntryKind.EXPENSE)) },
                label = { Text("Expense") },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = state.kind == EntryKind.INCOME,
                onClick = { onChange(state.copy(kind = EntryKind.INCOME)) },
                label = { Text("Income") },
                modifier = Modifier.weight(1f),
            )
            FilterChip(selected = false, onClick = onSwitchToTransfer, label = { Text("Transfer") }, modifier = Modifier.weight(1f))
        }

        LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { OutlinedTextField(state.draft.title, { onChange(state.copy(draft = state.draft.copy(title = it))) }, label = { Text("Titolo") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(state.draft.amount.removePrefix("-"), { onChange(state.copy(draft = state.draft.copy(amount = it))) }, label = { Text("Amount") }, modifier = Modifier.weight(1f), singleLine = true)
                    CurrencyField(state.draft.currency, accounts.map { it.currency }.distinct()) { onChange(state.copy(draft = state.draft.copy(currency = it))) }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Prodotti acquistati", style = MaterialTheme.typography.titleMedium)
                    Text("Optional details: their sum may differ from the amount charged.", style = MaterialTheme.typography.bodySmall)
                    state.draft.lineItems.forEachIndexed { index, line ->
                        fun change(value: LineItemDraft) {
                            onChange(state.copy(draft = state.draft.copy(lineItems = state.draft.lineItems.toMutableList().apply { set(index, value) })))
                        }
                        val existingPhoto = productPhoto(existingAttachments, line.uuid).takeUnless { line.removePhoto || line.photo != null }
                        val photo = line.photo?.let { HubPhoto(line.uuid, line.uuid, it.uri, "Foto ${line.name}") }
                            ?: existingPhoto?.toHubPhoto(context)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (photo != null) HubSquarePhotoThumbnail(photo, size = 48.dp, onClick = { previewPhoto = photo })
                            else Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.size(48.dp)) {
                                Box(contentAlignment = Alignment.Center) { Text("▣") }
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(line.name, { change(line.copy(name = it, productId = null)) }, label = { Text("Prodotto ${index + 1}") }, modifier = Modifier.weight(1f))
                        }
                        Row {
                            TextButton(onClick = { photoTarget = line.uuid; pickProductPhoto() }) { Text(if (photo == null) "Add Photos" else "Cambia foto") }
                            if (photo != null) TextButton(onClick = { change(line.copy(photo = null, removePhoto = true)) }) { Text("Remove photo") }
                        }
                        if (existingPhoto != null && retainedPhotos[existingPhoto.id] == false) {
                            Text("Original not yet saved: reconnect the source or choose the photo again. ${existingPhoto.uri}", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(line.quantity, { change(line.copy(quantity = it)) }, label = { Text("Quantity") }, modifier = Modifier.weight(1f))
                            OutlinedTextField(line.unitPrice, { change(line.copy(unitPrice = it)) }, label = { Text("Unit price") }, modifier = Modifier.weight(1f))
                        }
                        TextButton(onClick = { onChange(state.copy(draft = state.draft.copy(lineItems = state.draft.lineItems.filterIndexed { i, _ -> i != index }))) }) { Text("Remove Product ${index + 1}") }
                    }
                    OutlinedButton(onClick = { onChange(state.copy(draft = state.draft.copy(lineItems = state.draft.lineItems + LineItemDraft()))) }) { Text("Add product to transaction") }
                }
            }
            item { DateTimeButton("Date", state.draft.occurredAt) { onChange(state.copy(draft = state.draft.copy(occurredAt = it))) } }
            if (state.draft.id == null) {
                item {
                    SinceWhenCreationControl(
                        timestampSources = listOf(
                            SinceWhenTimestampSource("transaction_date", stringResource(R.string.since_when_transaction_date), Instant.parse(state.draft.occurredAt).toEpochMilli(), true),
                            SinceWhenTimestampSource("added_at", stringResource(R.string.since_when_added_to_ph), addedAt),
                        ),
                        enabled = createSinceWhen,
                        selectedSourceId = sinceWhenSourceId,
                        saving = saving,
                        onEnabledChange = { createSinceWhen = it },
                        onSourceSelected = { sinceWhenSourceId = it },
                    )
                }
            }
            item { AccountField(accounts, state.draft.accountId) { account -> onChange(state.copy(draft = state.draft.copy(accountId = account.id, currency = account.currency))) } }
            item { CategoryTagPicker(state.draft.category) { onChange(state.copy(draft = state.draft.copy(category = it))) } }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Optional context", style = MaterialTheme.typography.labelLarge)
                    HubFacetChips(selectedFacets, maxVisible = 3, onClick = { facetPickerOpen = true })
                    OutlinedButton(onClick = { facetPickerOpen = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Search people, places, substances, tags…")
                    }
                }
            }
            item { OutlinedTextField(state.draft.chain, { onChange(state.copy(draft = state.draft.copy(chain = it))) }, label = { Text("Esercente / catena") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
            item { OutlinedTextField(state.draft.notes, { onChange(state.copy(draft = state.draft.copy(notes = it))) }, label = { Text("Nota") }, modifier = Modifier.fillMaxWidth(), minLines = 2) }

            if (state.draft.recurrenceId == null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(recurring, { recurring = it })
                                Spacer(Modifier.width(8.dp))
                                Text("Recurring transaction", fontWeight = FontWeight.SemiBold)
                            }
                            if (recurring) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(!lastBusinessDay, { lastBusinessDay = false })
                                    Text("Day of month")
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedTextField(recurrenceDay.toString(), { recurrenceDayOverride = it.toIntOrNull()?.coerceIn(1, 31) ?: recurrenceDayOverride }, modifier = Modifier.width(76.dp), singleLine = true)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(lastBusinessDay, { lastBusinessDay = true })
                                    Text("Last working day")
                                }
                                OutlinedTextField(recurrenceReminderDays?.toString().orEmpty(), { recurrenceReminderDays = it.toIntOrNull()?.coerceAtLeast(0) }, label = { Text("Reminder lead time in days") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            }
                        }
                    }
                }
            } else {
                item { Text("This transaction belongs to a series. Edit the series in Recurring transactions.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Promemoria", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                            if (state.draft.reminderAt == null) {
                                TextButton(onClick = {
                                    onRequestNotifications()
                                    pickDateTime(context, Instant.now().plusSeconds(3600)) { onChange(state.copy(draft = state.draft.copy(reminderAt = it))) }
                                }) { Text("Add") }
                            } else {
                                TextButton(onClick = { onChange(state.copy(draft = state.draft.copy(reminderAt = null))) }) { Text("Remove") }
                            }
                        }
                        state.draft.reminderAt?.let { Text(formatDateTime(it), style = MaterialTheme.typography.bodySmall) }
                        Text("It also applies to a single future non-recurring transaction.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            item {
                AttachmentEditor(
                    existingAttachments.filterNot { it.kind.startsWith("PHOTO_ITEM:") },
                    pendingAttachments,
                    linkText,
                    { linkText = it },
                    { pickDocument() },
                    {
                        val link = linkText.trim()
                        if (link.isNotEmpty()) {
                            pendingAttachments = pendingAttachments + AttachmentDraft("PHOTO_URL", link, link)
                            linkText = ""
                        }
                    },
                    onDeleteAttachment,
                    { index -> pendingAttachments = pendingAttachments.toMutableList().also { it.removeAt(index) } },
                )
            }
            if (state.draft.id != null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Oggetti posseduti", fontWeight = FontWeight.SemiBold)
                            if (ownedItems.isEmpty()) {
                                Text(
                                    "You can track a purchase as an item you own.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            ownedItems.forEach { item ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.name, modifier = Modifier.weight(1f))
                                    TextButton(enabled = !saving, onClick = { onRemoveOwnedItem(item) }) { Text("Remove") }
                                }
                            }
                            OutlinedTextField(
                                value = ownedItemName,
                                onValueChange = { ownedItemName = it },
                                label = { Text("Object Name") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                            )
                            Button(
                                enabled = !saving && ownedItemName.isNotBlank(),
                                onClick = { onTrackOwnedItem(ownedItemName) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Track as object") }
                        }
                    }
                }
            }
            state.draft.transactionUuid?.let { uuid ->
                item {
                    com.gernalix.personalhub.core.hubcontext.HubContextLinks(
                        HubEntityRef("soldi", "transaction", uuid),
                    )
                    ShipmentBacklinks(uuid)
                }
            }
            item { Spacer(Modifier.height(4.dp)) }
        }

        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = valid && !saving, onClick = { onSave(state.draft, recurrenceDraft(), pendingAttachments, true, createSinceWhen, sinceWhenSourceId) }, modifier = Modifier.weight(1f)) { Text("Save and New") }
            Button(enabled = valid && !saving, onClick = { onSave(state.draft, recurrenceDraft(), pendingAttachments, false, createSinceWhen, sinceWhenSourceId) }, modifier = Modifier.weight(1f)) { Text("Save") }
        }
    }

    if (facetPickerOpen) {
        HubFacetPickerDialog(
            namespace = HubTagNamespaces.SOLDI,
            selected = selectedFacets,
            allowedModules = setOf("people", "places", "substances"),
            onSelectedChange = { values ->
                selectedFacets = values
                val personRefs = values.filter { it.ref.moduleId == "people" }.map { it.ref }
                val placeRefs = values.filter { it.ref.moduleId == "places" }.map { it.ref }
                val contextRefs = values.filterNot { it.ref.moduleId == "tags" }.map { it.ref }.toSet()
                val selectedTagNames = values.filter { it.ref.moduleId == "tags" }.map { it.label }
                onChange(state.copy(draft = state.draft.copy(
                    personId = personRefs.firstOrNull()?.canonicalId?.let { publicId -> people.firstOrNull { it.publicId == publicId }?.id },
                    placeId = placeRefs.firstOrNull()?.canonicalId?.takeIf { id -> places.any { it.id == id } },
                    tags = selectedTagNames.joinToString(", "),
                    contextRefs = contextRefs,
                )))
            },
            onDismiss = { facetPickerOpen = false },
        )
    }
    previewPhoto?.let { photo ->
        AlertDialog(onDismissRequest = { previewPhoto = null }, confirmButton = { TextButton(onClick = { previewPhoto = null }) { Text("Close") } },
            title = { Text("Anteprima foto") }, text = { HubSquarePhotoThumbnail(photo, modifier = Modifier.fillMaxWidth()) })
    }
}

@Composable
internal fun TransferEditorV2(
    state: TransferUiState,
    session: Any,
    accounts: List<FinanceAccount>,
    people: List<PersonChoice>,
    tags: List<String>,
    existingAttachments: List<FinanceAttachment>,
    onBack: () -> Unit,
    onChange: ((TransferUiState) -> TransferUiState) -> Unit,
    onRequestNotifications: () -> Unit,
    onDeleteAttachment: (FinanceAttachment) -> Unit,
    saving: Boolean,
    onSave: (TransferUiState, RecurrenceDraft?, List<AttachmentDraft>) -> Unit,
) = key(session) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ocr = remember { ReceiptOcrProcessor() }
    val currentAccounts by rememberUpdatedState(accounts)
    var ocrBusy by remember { mutableStateOf(false) }
    var ocrError by remember { mutableStateOf<String?>(null) }
    var pendingAttachments by remember { mutableStateOf<List<AttachmentDraft>>(emptyList()) }
    var linkText by remember { mutableStateOf("") }
    var recurring by remember { mutableStateOf(false) }
    var lastBusinessDay by remember { mutableStateOf(false) }
    var recurrenceDayOverride by remember { mutableStateOf<Int?>(null) }
    val recurrenceDay = recurrenceDayOverride ?: localDate(state.occurredAt).dayOfMonth
    var recurrenceReminderDays by remember { mutableStateOf<Int?>(null) }
    var facetPickerOpen by remember { mutableStateOf(false) }
    var selectedFacets by remember { mutableStateOf<List<HubEntitySummary>>(emptyList()) }
    LaunchedEffect(Unit) {
        val entities = HubContextRuntime.summaries(state.contextRefs).values
        val tagValues = state.tags.split(',').map(String::trim).filter(String::isNotEmpty).mapNotNull { name ->
            HubContextRuntime.tags().search(HubTagNamespaces.SOLDI, name).firstOrNull {
                SharedTagEngine.normalize(it.name) == SharedTagEngine.normalize(name)
            }?.let { tag -> HubEntitySummary(HubEntityRef("tags", "tag", tag.id), tag.name, tag.namespace, attributes = mapOf("icon" to (tag.icon ?: "🏷"))) }
        }
        selectedFacets = (entities + tagValues).distinctBy { it.ref }
    }
    fun applyTransferFacets(values: List<HubEntitySummary>) {
        val facets = values.distinctBy { it.ref }
        selectedFacets = facets
        onChange { current ->
            current.copy(
                personId = null,
                contextRefs = facets.filterNot { it.ref.moduleId == "tags" }.mapTo(linkedSetOf()) { it.ref },
                tags = facets.filter { it.ref.moduleId == "tags" }.joinToString(", ") { it.label },
            )
        }
    }

    val pickDocument = rememberHubPhotoPicker(arrayOf("image/*", "application/pdf")) { selected ->
        pendingAttachments = pendingAttachments + AttachmentDraft(
            if (selected.mimeType?.startsWith("image/", ignoreCase = true) == true) "PHOTO_URI" else "URI",
            selected.reference,
            selected.displayName,
            selected.mimeType,
        )
    }

    val screenshotContract = remember { ActivityResultContracts.GetContent() }
    val screenshotLauncher = rememberLauncherForActivityResult(screenshotContract) { uri ->
        if (uri == null) {
            ocrBusy = false
        } else {
            scope.launch {
                try {
                    val text = ocr.recognize(context, uri)
                    ensureActive()
                    val candidate = RevolutScreenshotParser.parse(text, currentAccounts)
                    if (candidate == null) {
                        ocrError = "Could not identify a complete Revolut transfer."
                    } else {
                        onChange { it.withRevolutScreenshot(candidate) }
                        if (candidate.sourceAccountId == null || candidate.targetAccountId == null) {
                            ocrError = "Select accounts for the currencies found in the screenshot."
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ocrError = error.message ?: "OCR failed"
                } finally {
                    ocrBusy = false
                }
            }
        }
    }

    val source = accounts.find { it.id == state.sourceAccountId }
    val target = accounts.find { it.id == state.targetAccountId }
    val effectiveRate = runCatching {
        if (state.sourceAmount.isBlank() || state.targetAmount.isBlank()) null else FinanceCapsule.effectiveRate(state.sourceAmount, state.targetAmount).toPlainString()
    }.getOrNull()

    fun recurrenceDraft(): RecurrenceDraft? {
        if (!recurring) return null
        val sourceAccount = source ?: return null
        val targetAccount = target ?: return null
        return RecurrenceDraft(
            title = state.title,
            amount = state.sourceAmount,
            currency = sourceAccount.currency,
            accountId = sourceAccount.id,
            personId = state.personId,
            notes = state.notes,
            tags = state.tags,
            dayOfMonth = if (lastBusinessDay) null else recurrenceDay,
            lastBusinessDay = lastBusinessDay,
            startDate = localDate(state.occurredAt).toString(),
            reminderDaysBefore = recurrenceReminderDays,
            kind = "TRANSFER",
            targetAccountId = targetAccount.id,
            targetAmount = state.targetAmount,
            quotedRate = state.quotedRate.trim().takeIf { it.isNotEmpty() },
            feeAmount = state.feeAmount.trim().takeIf { it.isNotEmpty() },
            feeCurrency = state.feeCurrency.trim().takeIf { it.isNotEmpty() },
            category = state.category,
            contextRefs = state.contextRefs,
        )
    }

    val valid = source != null && target != null && source.id != target.id && state.sourceAmount.isNotBlank() && state.targetAmount.isNotBlank()

    Column(Modifier.fillMaxSize()) {
        EditorHeader(if (state.transferId == null) "Transfer" else "Edit Transfer", onBack)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(
                selected = !state.crossCurrency,
                enabled = !ocrBusy && !saving,
                onClick = {
                    onChange { current ->
                        val currentSource = accounts.find { it.id == current.sourceAccountId }
                        val sameCurrencyTarget = currentSource?.let { s -> accounts.firstOrNull { it.id != s.id && it.currency == s.currency } }
                        current.copy(
                            crossCurrency = false,
                            title = if (current.title in setOf("Currency exchange", "Cambio valuta")) "Transfer" else current.title,
                            targetAccountId = sameCurrencyTarget?.id,
                            targetAmount = current.sourceAmount,
                            quotedRate = "",
                            feeAmount = "",
                            feeCurrency = currentSource?.currency.orEmpty(),
                        )
                    }
                },
                label = { Text("Semplice") },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = state.crossCurrency,
                enabled = !ocrBusy && !saving,
                onClick = {
                    onChange { current ->
                        current.copy(crossCurrency = true, title = if (current.title in setOf("Transfer", "Trasferimento")) "Currency exchange" else current.title)
                    }
                },
                label = { Text("Cross-currency") },
                modifier = Modifier.weight(1f),
            )
        }

        LazyColumn(Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.crossCurrency) {
                item {
                    OutlinedButton(
                        onClick = {
                            if (!ocrBusy && !saving) {
                                ocrBusy = true
                                ocrError = null
                                try {
                                    screenshotLauncher.launch("image/*")
                                } catch (_: ActivityNotFoundException) {
                                    ocrBusy = false
                                    ocrError = "No image selector available."
                                }
                            }
                        },
                        enabled = !ocrBusy && !saving,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (ocrBusy) "Lettura screenshot…" else "▣  Import from Revolut screenshot") }
                }
            }
            ocrError?.let { error ->
                item { Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            item { OutlinedTextField(state.title, { title -> onChange { it.copy(title = title) } }, label = { Text("Titolo") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
            item { AccountField(accounts, state.sourceAccountId, "Da conto") { account -> onChange { it.copy(sourceAccountId = account.id, feeCurrency = it.feeCurrency.ifBlank { account.currency }) } } }
            item {
                OutlinedTextField(
                    state.sourceAmount,
                    { amount -> onChange { it.copy(sourceAmount = amount, targetAmount = if (it.crossCurrency) it.targetAmount else amount) } },
                    label = { Text("Amount to be taken ${currencyLabel(source?.currency.orEmpty())}") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
            item { Text("⇅", modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.headlineSmall) }
            item {
                val targetChoices = if (state.crossCurrency || source == null) accounts else accounts.filter { it.id != source.id && it.currency == source.currency }
                AccountField(targetChoices, state.targetAccountId, "A conto") { account ->
                    onChange { it.copy(targetAccountId = account.id, targetAmount = if (it.crossCurrency) it.targetAmount else it.sourceAmount) }
                }
            }
            item { OutlinedTextField(state.targetAmount, { amount -> onChange { it.copy(targetAmount = amount) } }, label = { Text("Amount to be received ${currencyLabel(target?.currency.orEmpty())}") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }

            if (state.crossCurrency) {
                item { OutlinedTextField(state.quotedRate, { rate -> onChange { it.copy(quotedRate = rate) } }, label = { Text("Exchange rate quoted (optional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(state.feeAmount, { amount -> onChange { it.copy(feeAmount = amount) } }, label = { Text("Commissione") }, modifier = Modifier.weight(1f), singleLine = true)
                        CurrencyField(state.feeCurrency.ifBlank { target?.currency ?: source?.currency ?: "DKK" }, accounts.map { it.currency }.distinct()) { currency -> onChange { it.copy(feeCurrency = currency) } }
                    }
                }
                effectiveRate?.let { rate -> item { Text("Actual rate: $rate ${currencyLabel(target?.currency.orEmpty())} for 1 ${currencyLabel(source?.currency.orEmpty())} (calculated from amounts)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
            }

            item { CategoryTagPicker(state.category) { category -> onChange { it.copy(category = category) } } }
            item {
                HubFacetChips(selectedFacets, onClick = { facetPickerOpen = true })
                OutlinedButton(onClick = { facetPickerOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("Context and tags") }
            }
            item { DateTimeButton("Date", state.occurredAt) { date -> onChange { it.copy(occurredAt = date) } } }
            item { OutlinedTextField(state.notes, { notes -> onChange { it.copy(notes = notes) } }, label = { Text("Nota") }, modifier = Modifier.fillMaxWidth(), minLines = 2) }

            if (state.transferId == null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) { Switch(recurring, { recurring = it }); Spacer(Modifier.width(8.dp)); Text("Recurrent transfer", fontWeight = FontWeight.SemiBold) }
                            if (recurring) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(!lastBusinessDay, { lastBusinessDay = false })
                                    Text("Day of month")
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedTextField(
                                        recurrenceDay.toString(),
                                        { recurrenceDayOverride = it.toIntOrNull()?.coerceIn(1, 31) ?: recurrenceDayOverride },
                                        modifier = Modifier.width(76.dp),
                                        singleLine = true,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(lastBusinessDay, { lastBusinessDay = true }); Text("Last working day") }
                                OutlinedTextField(recurrenceReminderDays?.toString().orEmpty(), { recurrenceReminderDays = it.toIntOrNull()?.coerceAtLeast(0) }, label = { Text("Reminder lead time in days") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            }
                        }
                    }
                }
            }

            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text("Promemoria", fontWeight = FontWeight.SemiBold); state.reminderAt?.let { Text(formatDateTime(it), style = MaterialTheme.typography.bodySmall) } }
                        TextButton(onClick = {
                            if (state.reminderAt == null) {
                                onRequestNotifications()
                                pickDateTime(context, Instant.now().plusSeconds(3600)) { date -> onChange { it.copy(reminderAt = date) } }
                            } else onChange { it.copy(reminderAt = null) }
                        }) { Text(if (state.reminderAt == null) "Add" else "Remove") }
                    }
                }
            }

            item {
                AttachmentEditor(
                    existingAttachments,
                    pendingAttachments,
                    linkText,
                    { linkText = it },
                    { pickDocument() },
                    {
                        val link = linkText.trim()
                        if (link.isNotEmpty()) { pendingAttachments = pendingAttachments + AttachmentDraft("PHOTO_URL", link, link); linkText = "" }
                    },
                    onDeleteAttachment,
                    { index -> pendingAttachments = pendingAttachments.toMutableList().also { it.removeAt(index) } },
                )
            }
        }

        Button(
            onClick = { if (!ocrBusy && !saving) onSave(state, recurrenceDraft(), pendingAttachments) },
            enabled = valid && !ocrBusy && !saving,
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        ) { Text("Save") }
    }
    if (facetPickerOpen) HubFacetPickerDialog(
        namespace = HubTagNamespaces.SOLDI,
        selected = selectedFacets,
        onSelectedChange = ::applyTransferFacets,
        onDismiss = { facetPickerOpen = false },
        allowedModules = setOf("people", "places", "substances"),
    )
}

@Composable
internal fun RecurrenceEditorV2(
    value: RecurrenceDraft,
    accounts: List<FinanceAccount>,
    people: List<PersonChoice>,
    tags: List<String>,
    onChange: (RecurrenceDraft) -> Unit,
    onBack: () -> Unit,
    onRequestNotifications: () -> Unit,
    onSave: () -> Unit,
) {
    var facetPickerOpen by remember { mutableStateOf(false) }
    var selectedFacets by remember(value.id) { mutableStateOf<List<HubEntitySummary>>(emptyList()) }
    LaunchedEffect(value.id) {
        val entities = HubContextRuntime.summaries(value.contextRefs).values
        val tagValues = value.tags.split(',').map(String::trim).filter(String::isNotEmpty).mapNotNull { name ->
            HubContextRuntime.tags().search(HubTagNamespaces.SOLDI, name).firstOrNull {
                SharedTagEngine.normalize(it.name) == SharedTagEngine.normalize(name)
            }?.let { tag -> HubEntitySummary(HubEntityRef("tags", "tag", tag.id), tag.name, tag.namespace, attributes = mapOf("icon" to (tag.icon ?: "🏷"))) }
        }
        selectedFacets = (entities + tagValues).distinctBy { it.ref }
    }
    fun applyFacets(values: List<HubEntitySummary>) {
        selectedFacets = values.distinctBy { it.ref }
        onChange(value.copy(
            personId = null,
            placeId = null,
            contextRefs = selectedFacets.filterNot { it.ref.moduleId == "tags" }.mapTo(linkedSetOf()) { it.ref },
            tags = selectedFacets.filter { it.ref.moduleId == "tags" }.joinToString(", ") { it.label },
        ))
    }
    val source = accounts.find { it.id == value.accountId }
    val target = accounts.find { it.id == value.targetAccountId }
    val transfer = value.kind == "TRANSFER"
    val crossCurrency = transfer && source != null && target != null && source.currency != target.currency
    val valid = value.title.isNotBlank() && value.amount.isNotBlank() && value.accountId.isNotBlank() && (!transfer || value.targetAccountId != null && value.targetAmount?.isNotBlank() == true)

    Column(Modifier.fillMaxSize()) {
        EditorHeader(if (value.id == null) "New recurring transaction" else "Edit recurrence", onBack)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("EXPENSE" to "Expense", "INCOME" to "Income", "TRANSFER" to "Transfer").forEach { (kind, label) ->
                FilterChip(
                    selected = value.kind == kind,
                    onClick = {
                        val targetCandidate = if (kind == "TRANSFER") value.targetAccountId ?: accounts.firstOrNull { it.id != value.accountId }?.id else null
                        onChange(value.copy(kind = kind, targetAccountId = targetCandidate, targetAmount = if (kind == "TRANSFER") value.targetAmount ?: value.amount.removePrefix("-") else null))
                    },
                    label = { Text(label) },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        LazyColumn(Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { OutlinedTextField(value.title, { onChange(value.copy(title = it)) }, label = { Text("Titolo") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value.amount.removePrefix("-"), { onChange(value.copy(amount = it)) }, label = { Text(if (transfer) "Importo da prelevare" else "Amount") }, modifier = Modifier.weight(1f), singleLine = true)
                    CurrencyField(value.currency, accounts.map { it.currency }.distinct()) { onChange(value.copy(currency = it)) }
                }
            }
            item { AccountField(accounts, value.accountId, if (transfer) "Da conto" else "Conto") { onChange(value.copy(accountId = it.id, currency = it.currency)) } }
            if (transfer) {
                item { AccountField(accounts.filter { it.id != value.accountId }, value.targetAccountId, "A conto") { onChange(value.copy(targetAccountId = it.id, targetAmount = value.targetAmount ?: value.amount.removePrefix("-"))) } }
                item { OutlinedTextField(value.targetAmount.orEmpty(), { onChange(value.copy(targetAmount = it)) }, label = { Text("Amount to be received ${currencyLabel(target?.currency.orEmpty())}") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                if (crossCurrency) {
                    item { OutlinedTextField(value.quotedRate.orEmpty(), { text -> onChange(value.copy(quotedRate = text.trim().takeIf { it.isNotEmpty() })) }, label = { Text("Exchange rate quoted (optional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(value.feeAmount.orEmpty(), { text -> onChange(value.copy(feeAmount = text.trim().takeIf { it.isNotEmpty() })) }, label = { Text("Commissione") }, modifier = Modifier.weight(1f), singleLine = true)
                            CurrencyField(value.feeCurrency ?: target.currency, accounts.map { it.currency }.distinct()) { onChange(value.copy(feeCurrency = it)) }
                        }
                    }
                }
            }
            item { CategoryTagPicker(value.category) { onChange(value.copy(category = it)) } }
            item {
                HubFacetChips(selectedFacets, onClick = { facetPickerOpen = true })
                OutlinedButton(onClick = { facetPickerOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("Context and tags") }
            }
            item { OutlinedTextField(value.chain, { onChange(value.copy(chain = it)) }, label = { Text("Esercente / catena") }, modifier = Modifier.fillMaxWidth(), singleLine = true) }
            item { Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(!value.lastBusinessDay, { onChange(value.copy(lastBusinessDay = false, dayOfMonth = value.dayOfMonth ?: LocalDate.now().dayOfMonth)) }); Text("Day of month"); Spacer(Modifier.width(8.dp)); OutlinedTextField(value.dayOfMonth?.toString().orEmpty(), { onChange(value.copy(dayOfMonth = it.toIntOrNull()?.coerceIn(1, 31), lastBusinessDay = false)) }, modifier = Modifier.width(76.dp), singleLine = true) } }
            item { Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(value.lastBusinessDay, { onChange(value.copy(lastBusinessDay = true, dayOfMonth = null)) }); Text("Last working day of the month") } }
            item { LocalDateButton("Inizio", value.startDate) { date -> if (date != null) onChange(value.copy(startDate = date)) } }
            item { LocalDateButton("End (optional)", value.endDate, allowClear = true) { onChange(value.copy(endDate = it)) } }
            item {
                OutlinedTextField(value.reminderDaysBefore?.toString().orEmpty(), { onChange(value.copy(reminderDaysBefore = it.toIntOrNull()?.coerceAtLeast(0))) }, label = { Text("Promemoria: giorni prima") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                TextButton(onClick = onRequestNotifications) { Text("Enable notifications") }
            }
            item { OutlinedTextField(value.notes, { onChange(value.copy(notes = it)) }, label = { Text("Nota") }, modifier = Modifier.fillMaxWidth(), minLines = 2) }
            item { Row(verticalAlignment = Alignment.CenterVertically) { Switch(value.enabled, { onChange(value.copy(enabled = it)) }); Spacer(Modifier.width(8.dp)); Text("Enabled") } }
        }
        Button(onClick = onSave, enabled = valid, modifier = Modifier.fillMaxWidth().padding(12.dp)) { Text("Save recurrence") }
    }
    if (facetPickerOpen) HubFacetPickerDialog(
        namespace = HubTagNamespaces.SOLDI,
        selected = selectedFacets,
        onSelectedChange = ::applyFacets,
        onDismiss = { facetPickerOpen = false },
        allowedModules = setOf("people", "places", "substances"),
    )
}

@Composable
private fun CategoryTagPicker(value: String, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var selected by remember(value) { mutableStateOf<List<HubEntitySummary>>(emptyList()) }
    LaunchedEffect(value) {
        selected = value.trim().takeIf(String::isNotEmpty)?.let { name ->
            HubContextRuntime.tags().search(HubTagNamespaces.SOLDI_CATEGORY, name).firstOrNull {
                SharedTagEngine.normalize(it.name) == SharedTagEngine.normalize(name)
            }?.let { tag -> listOf(HubEntitySummary(HubEntityRef("tags", "tag", tag.id), tag.name, tag.namespace, attributes = mapOf("icon" to (tag.icon ?: "🏷"))) ) }
        }.orEmpty()
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HubFacetChips(selected, maxVisible = 1, onClick = { open = true })
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (selected.isEmpty()) "Primary category tag" else "Change primary category")
        }
    }
    if (open) HubFacetPickerDialog(
        namespace = HubTagNamespaces.SOLDI_CATEGORY,
        selected = selected,
        onSelectedChange = { values ->
            selected = values.filter { it.ref.moduleId == "tags" }.takeLast(1)
            onChange(selected.singleOrNull()?.label.orEmpty())
        },
        onDismiss = { open = false },
        allowedModules = setOf("category-tags-only"),
    )
}

@Composable
internal fun AccountEditorV2(value: FinanceAccount, onChange: (FinanceAccount) -> Unit, onBack: () -> Unit, onSave: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        EditorHeader("Conto", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(value.name, { onChange(value.copy(name = it)) }, label = { Text("Account name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(value.currency, { onChange(value.copy(currency = it.uppercase())) }, label = { Text("Currency") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(value.openingBalance, { onChange(value.copy(openingBalance = it)) }, label = { Text("Initial balance") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            DateTimeButton("Opened on", Instant.ofEpochMilli(value.openedAt).toString()) { onChange(value.copy(openedAt = Instant.parse(it).toEpochMilli())) }
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(value.included, { onChange(value.copy(included = it)) }); Text("Include in assets") }
        }
        Button(onClick = onSave, enabled = value.name.isNotBlank() && value.currency.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(12.dp)) { Text("Save") }
    }
}

@Composable
private fun AttachmentEditor(
    existing: List<FinanceAttachment>,
    pending: List<AttachmentDraft>,
    linkText: String,
    onLinkText: (String) -> Unit,
    onPickFile: () -> Unit,
    onAddLink: () -> Unit,
    onDeleteExisting: (FinanceAttachment) -> Unit,
    onDeletePending: (Int) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Photos and attachments", fontWeight = FontWeight.SemiBold)
            Text(
                "The backup includes selected files. For photos added by URL, it keeps the link.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onPickFile) { Text("Add photos or PDFs") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(linkText, onLinkText, label = { Text("URL foto remota") }, modifier = Modifier.weight(1f), singleLine = true)
                TextButton(onClick = onAddLink) { Text("+") }
            }
            existing.forEach { attachment ->
                AttachmentRow(
                    title = attachment.title.ifBlank { attachment.uri },
                    uri = attachment.uri,
                    isPhoto = attachment.isDisplayPhoto(),
                    photo = attachment.toHubPhoto(LocalContext.current),
                ) { onDeleteExisting(attachment) }
            }
            pending.forEachIndexed { index, attachment ->
                AttachmentRow(
                    title = attachment.title.ifBlank { attachment.uri },
                    uri = attachment.uri,
                    isPhoto = attachment.kind.startsWith("PHOTO_") ||
                        attachment.mimeType?.startsWith("image/", ignoreCase = true) == true,
                ) { onDeletePending(index) }
            }
        }
    }
}

@Composable
private fun AttachmentRow(title: String, uri: String, isPhoto: Boolean, photo: HubPhoto? = null, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (isPhoto) {
            HubSquarePhotoThumbnail(photo ?: HubPhoto(uri, uri, uri, title.ifBlank { "Transaction photo" }), size = 46.dp)
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(uri, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = onDelete) { Text("×") }
    }
}


@Composable
private fun ShipmentBacklinks(transactionUuid: String) {
    val context = LocalContext.current
    val orders by androidx.compose.runtime.produceState(
        initialValue = emptyList<Pair<String, android.content.Intent>>(),
        transactionUuid,
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.gernalix.personalhub.soldi.api.SoldiParcelLinks.forTransaction(context, transactionUuid)
        }
    }
    if (orders.isNotEmpty()) {
        Text("Related Orders", style = MaterialTheme.typography.titleMedium)
        orders.forEach { (title, intent) ->
            TextButton(onClick = { context.startActivity(intent) }) { Text(title) }
        }
    }
}
