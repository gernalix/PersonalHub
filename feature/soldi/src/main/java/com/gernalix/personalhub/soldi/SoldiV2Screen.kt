package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.ui.reviewSinceWhenCreate

import com.gernalix.personalhub.soldi.capsules.playsubscriptions.PlaySubscriptionsCapsule
import com.gernalix.personalhub.core.ui.HubFeedbackHost

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.core.database.capsules.soldi.*
import com.gernalix.personalhub.soldi.receipt.*
import com.gernalix.personalhub.soldi.hub.SoldiTransactionHubAdapter
import com.gernalix.personalhub.core.ui.launchSinceWhenCreate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

@Composable
internal fun SoldiV2Screen(
    capsule: FinanceCapsule,
    finish: () -> Unit,
    hubTransactionUuid: String? = null,
) {
    val accounts by capsule.accounts.collectAsStateWithLifecycle(emptyList())
    val transactions by capsule.transactions.collectAsStateWithLifecycle(emptyList())
    val allAttachments by capsule.allAttachments.collectAsStateWithLifecycle(emptyList())
    val ownedItems by capsule.ownedItems.collectAsStateWithLifecycle(emptyList())
    val transfers by capsule.transfers.collectAsStateWithLifecycle(emptyList())
    val macros by capsule.macros.collectAsStateWithLifecycle(emptyList())
    val recurrences by capsule.recurrences.collectAsStateWithLifecycle(emptyList())
    val people by capsule.people.collectAsStateWithLifecycle(emptyList())
    val places by capsule.places.collectAsStateWithLifecycle(emptyList())
    val tags by capsule.tagNames.collectAsStateWithLifecycle(emptyList())
    val transactionTagNames by capsule.transactionTagNames.collectAsStateWithLifecycle(emptyMap())
    val fieldContextRefs by capsule.fieldContextRefs.collectAsStateWithLifecycle(emptyMap())
    val fieldTagIds by capsule.fieldTagIds.collectAsStateWithLifecycle(emptyMap<String, String>() to emptyMap())
    val products by capsule.products.collectAsStateWithLifecycle(emptyList())

    val context = LocalContext.current
    val bankingSuggestionExpiredMessage = stringResource(R.string.banking_suggestion_expired)
    val bankingArchiveReadErrorMessage = stringResource(R.string.banking_archive_read_error)
    val receiptAliasesFailedMessage = stringResource(R.string.receipt_aliases_failed)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val prefs = remember { SoldiViewPrefs(context.applicationContext) }
    val semanticEngine = remember(capsule) { FinancePhotoSemanticEngine(context.applicationContext, capsule) }
    val bankingRepository = remember { BankingRepository(context.applicationContext) }
    DisposableEffect(semanticEngine) { onDispose { semanticEngine.close() } }
    LaunchedEffect(capsule) { withContext(Dispatchers.IO) { capsule.retainLegacyPhotos() } }

    var tab by rememberSaveable { mutableStateOf(SoldiTab.TRANSACTIONS) }
    var bottom by rememberSaveable { mutableStateOf(BottomDestination.HOME) }
    var archive by remember { mutableStateOf(BankingArchiveData()) }
    var ledgerBankingMetadata by remember { mutableStateOf<Map<String, BankingTransactionMetadata>>(emptyMap()) }
    var bankingState by remember { mutableStateOf(BankingReconciliationState()) }
    var selectedFacet by remember { mutableStateOf<SoldiFacet?>(null) }
    var browseFacets by remember { mutableStateOf(false) }
    var archiveRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(capsule) {
        try {
            if (bankingRepository.backfillArchiveIdentities()) archiveRevision++
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Offline access to the previously acquired data remains available.
        }
    }
    LaunchedEffect(archiveRevision, capsule) {
        try {
            val loaded = bankingRepository.loadArchive()
            archive = loaded
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            snackbar.showSnackbar(bankingArchiveReadErrorMessage)
        }
    }
    LaunchedEffect(bottom, archive) {
        try {
            val state = withContext(Dispatchers.IO) { bankingRepository.reconciliationState() }
            bankingState = state
            ledgerBankingMetadata = withContext(Dispatchers.Default) { archive.ledgerMetadata(state) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            snackbar.showSnackbar(bankingArchiveReadErrorMessage)
        }
    }
    var month by rememberSaveable { mutableStateOf(YearMonth.now()) }
    // Re-read the persisted bank snapshot and mapping when returning from Home banking.
    // No provider request and no writes to the ledger.
    val showCurrentBalances = bottom == BottomDestination.ACCOUNTS ||
        (bottom == BottomDestination.HOME && tab == SoldiTab.OVERVIEW)
    val bankingDisplay by key(showCurrentBalances) {
        produceState<BankingDisplayState?>(null) {
            if (showCurrentBalances) value = withContext(Dispatchers.IO) {
                runCatching {
                    BankingDisplayState(bankingRepository.cached(), bankingRepository.reconciliationState().accountLinks)
                }.getOrNull()
            }
        }
    }
    val displayBalances = remember(showCurrentBalances, accounts, transactions, bankingDisplay) {
        if (showCurrentBalances) accountDisplayBalances(accounts, transactions.map { it.value }, bankingDisplay)
        else emptyMap()
    }
    var viewOptions by remember { mutableStateOf(prefs.load()) }
    var showViewOptions by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var globalSearchQuery by rememberSaveable { mutableStateOf("") }
    var globalSearchMode by rememberSaveable { mutableStateOf(SoldiSearchMode.SEARCH) }
    // A configuration change may recreate the activity in the middle of an edit.
    // Keep unsaved data in memory for this profile, outside saved state and the ledger.
    val profile = remember(context) {
        com.gernalix.personalhub.core.database.DatabaseProfiles.activeProfileId(context.applicationContext)
    }
    var editor by retain(profile) { mutableStateOf<SoldiEditor?>(null) }
    var pendingBankingSuggestion by retain(profile) { mutableStateOf<BankingSuggestion?>(null) }
    var recurrenceEditor by remember { mutableStateOf<RecurrenceDraft?>(null) }
    var accountEditor by retain(profile) { mutableStateOf<FinanceAccount?>(null) }
    var receiptDraft by remember { mutableStateOf<ReceiptImportDraft?>(null) }
    var busy by remember { mutableStateOf(false) }
    val tagsByTransaction = remember(transactions, transactionTagNames) {
        transactions.associate { it.value.id to transactionTagNames[it.value.uuid].orEmpty() }
    }
    val facetIndex by produceState(SoldiFacetIndex(), transactions, accounts, tagsByTransaction, ledgerBankingMetadata,
        archive, bankingState, products, recurrences, macros, people, fieldTagIds, fieldContextRefs) {
        value = withContext(Dispatchers.Default) {
            buildSoldiFacetIndex(transactions, accounts, tagsByTransaction, ledgerBankingMetadata, archive,
                bankingState, products, macros.associate { it.id to it.title }, recurrences.associate { it.id to it.title },
                people.mapNotNull { person -> person.publicId?.let { person.id to it } }.toMap(),
                fieldTagIds.first, fieldTagIds.second, fieldContextRefs)
        }
    }

    var projected by remember { mutableStateOf<List<ProjectedOccurrence>>(emptyList()) }
    var handledUuid by rememberSaveable { mutableStateOf<String?>(null) }
    val textSearchActive = editor == null && searchOpen && globalSearchMode.usesTextQuery(globalSearchQuery)
    val photoSearchEntries = if (textSearchActive) {
        capsule.photoSearchEntries.collectAsStateWithLifecycle(emptyList()).value
    } else emptyList()
    val readyPhotoSources = remember(photoSearchEntries) {
        photoSearchEntries.asSequence()
            .filter {
                it.hasReadyEmbedding && it.modelId == FinanceSemanticModelSpec.MODEL_ID &&
                    it.modelVersion == FinanceSemanticModelSpec.MODEL_VERSION
            }
            .associate { it.attachmentId to (it.transactionId to it.sourceHash) }
    }
    val currentPhotoSources by rememberUpdatedState(readyPhotoSources)
    var semanticMatches by remember(semanticEngine, globalSearchQuery, textSearchActive) {
        mutableStateOf<List<FinanceSemanticMatch>>(emptyList())
    }
    val liveSemanticMatches = remember(semanticMatches, readyPhotoSources) {
        semanticMatches.filter { readyPhotoSources[it.attachmentId] == (it.transactionId to it.sourceHash) }
    }
    var objectMatches by remember(semanticEngine) { mutableStateOf<List<FinanceSemanticMatch>>(emptyList()) }
    var findObjectDialog by remember { mutableStateOf(false) }
    var semanticBusy by remember { mutableStateOf(false) }

    val photoByTransaction = remember(allAttachments) {
        allAttachments
            .groupBy { it.transactionId }
            .mapNotNull { (transactionId, attachments) ->
                preferredTransactionPhoto(attachments)?.let { transactionId to it }
            }
            .toMap()
    }
    val photosByProduct = remember(allAttachments) {
        allAttachments.filter { it.kind.startsWith("PHOTO_ITEM:") }
            .groupBy { it.kind.removePrefix("PHOTO_ITEM:") }
            .mapNotNull { (uuid, photos) -> photos.singleOrNull()?.let { uuid to it } }.toMap()
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val findObjectGallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                semanticBusy = true
                try {
                    objectMatches = semanticEngine.findSimilar(uri)
                    globalSearchMode = SoldiSearchMode.OBJECT
                    searchOpen = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    snackbar.showSnackbar(error.message ?: "Photo Search Failed")
                } finally {
                    semanticBusy = false
                }
            }
        }
    }
    val findObjectCamera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) {
            scope.launch {
                semanticBusy = true
                try {
                    objectMatches = semanticEngine.findSimilar(bitmap)
                    globalSearchMode = SoldiSearchMode.OBJECT
                    searchOpen = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    snackbar.showSnackbar(error.message ?: "Photo Search Failed")
                } finally {
                    bitmap.recycle()
                    semanticBusy = false
                }
            }
        }
    }

    fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar(e.message ?: "Operation failed")
            } finally {
                busy = false
            }
        }
    }

    suspend fun afterMovementSaved(failureMessage: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            snackbar.showSnackbar(failureMessage)
        }
    }

    val receiptOcr = remember { ReceiptOcrProcessor() }
    val receiptParser = remember { ReceiptParser() }
    val aliases = remember(capsule) { ReceiptProductAliasStore(context.applicationContext) }
    val receiptPreferences = remember { ReceiptEnrichmentPreferences(context.applicationContext) }
    val receiptLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runAction {
            val raw = receiptOcr.recognize(context, uri)
            val catalog = products
            receiptDraft = withContext(Dispatchers.IO) {
                receiptParser.parse(raw).toImportDraft(catalog, aliases)
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { capsule.materializeDueRecurrences() }
        runCatching { FinanceReminderScheduler.reschedule(context.applicationContext) }
    }

    LaunchedEffect(semanticEngine, allAttachments) {
        try {
            semanticEngine.backfill(allAttachments)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Photo indexing is optional; other Soldi functions stay available.
        }
    }

    LaunchedEffect(semanticEngine, globalSearchQuery, textSearchActive) {
        if (textSearchActive) {
            delay(180)
            var queryEmbedding: FloatArray? = null
            snapshotFlow { currentPhotoSources }.conflate().collect { sources ->
                if (sources.isEmpty()) {
                    semanticMatches = emptyList()
                } else {
                    try {
                        val vector = queryEmbedding ?: semanticEngine.textEmbedding(globalSearchQuery)
                            .also { queryEmbedding = it }
                        semanticMatches = semanticEngine.rankText(vector)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Still-current results remain visible if a refresh fails.
                    }
                }
            }
        }
    }

    LaunchedEffect(month, recurrences.map { it.id to it.updatedAt },
        transactions.map { Triple(it.value.id, it.value.recurrenceId, it.value.occurrenceKey) }) {
        val from = minOf(LocalDate.now(), month.atDay(1))
        projected = runCatching { capsule.projectedOccurrences(from, month.atEndOfMonth()) }.getOrDefault(emptyList())
    }

    val rowMap = remember(transactions) { transactions.associateBy { it.value.id } }

    fun openTransaction(row: TransactionView) {
        pendingBankingSuggestion = null
        val transfer = transfers.firstOrNull {
            it.sourceTransactionId == row.value.id || it.targetTransactionId == row.value.id
        }
        if (transfer != null) {
            val source = rowMap[transfer.sourceTransactionId]
            val target = rowMap[transfer.targetTransactionId]
            if (source != null && target != null) {
                runAction {
                    editor = SoldiEditor.Transfer(transferState(
                        transfer, source, target, tagsByTransaction[source.value.id].orEmpty(),
                        capsule.contextRefs("transaction", source.value.uuid),
                    ))
                }
            }
        } else {
            editor = SoldiEditor.Transaction(
                row.toDraft(tagsByTransaction[row.value.id].orEmpty()),
                if (BigDecimal(row.value.amount).signum() < 0) EntryKind.EXPENSE else EntryKind.INCOME,
            )
        }
    }

    LaunchedEffect(hubTransactionUuid, transactions, transfers, tagsByTransaction) {
        val uuid = hubTransactionUuid ?: return@LaunchedEffect
        if (handledUuid == uuid) return@LaunchedEffect
        val row = transactions.firstOrNull { it.value.uuid == uuid } ?: return@LaunchedEffect
        openTransaction(row)
        handledUuid = uuid
    }

    val attachmentOwnerId = when (val current = editor) {
        is SoldiEditor.Transaction -> current.draft.id
        is SoldiEditor.Transfer -> current.state.sourceTransactionId
        null -> null
    }
    val existingAttachments = rememberFinanceAttachments(capsule, attachmentOwnerId)
    val currentOwnedItems = remember(ownedItems, attachmentOwnerId) {
        if (attachmentOwnerId == null) emptyList() else ownedItems.filter { it.sourceTransactionId == attachmentOwnerId }
    }

    SoldiValueHost(facetIndex) {
    Scaffold(
        snackbarHost = { HubFeedbackHost(snackbar) },
        topBar = {
            if (editor == null && recurrenceEditor == null && accountEditor == null && receiptDraft == null && !searchOpen) {
                if (bottom == BottomDestination.HOME) {
                    SoldiTopBar(
                        tab = tab,
                        onTab = { tab = it },
                        onClose = finish,
                        onSearch = {
                            globalSearchMode = SoldiSearchMode.SEARCH
                            searchOpen = true
                        },
                        onViewOptions = { showViewOptions = true },
                        onMore = { showMore = true },
                    )
                } else {
                    ManagementTopBar(
                        title = when (bottom) {
                            BottomDestination.CARDS -> "Cards"
                            BottomDestination.ACCOUNTS -> "Accounts"
                            BottomDestination.CATEGORIES -> "Categories"
                            BottomDestination.RECURRENCES -> "Recurring transactions"
                            BottomDestination.GMAIL -> "Gmail and reconciliation"
                            BottomDestination.SUBSCRIPTIONS -> "Google Play subscriptions"
                            BottomDestination.BANKS -> stringResource(R.string.banking_title)
                            else -> "Finance"
                        },
                        onHome = { bottom = BottomDestination.HOME },
                        onMore = { showMore = true },
                    )
                }
            }
        },
        bottomBar = {
            if (editor == null && recurrenceEditor == null && accountEditor == null && receiptDraft == null && !searchOpen) {
                SoldiBottomBar(bottom) { destination ->
                    if (destination == BottomDestination.MORE) showMore = true else bottom = destination
                }
            }
        },
        floatingActionButton = {
            if (!busy && editor == null && recurrenceEditor == null && accountEditor == null && receiptDraft == null && !searchOpen) {
                when (bottom) {
                    BottomDestination.HOME -> if (tab == SoldiTab.TRANSACTIONS) FloatingActionButton(onClick = {
                        pendingBankingSuggestion = null
                        editor = SoldiEditor.Transaction(defaultTransaction(accounts), EntryKind.EXPENSE)
                    }) { Text("+") }
                    BottomDestination.ACCOUNTS -> FloatingActionButton(onClick = { accountEditor = FinanceAccount(name = "", currency = accounts.firstOrNull()?.currency ?: "DKK", openedAt = System.currentTimeMillis()) }) { Text("+") }
                    BottomDestination.RECURRENCES -> FloatingActionButton(onClick = {
                        val draft = defaultRecurrence(accounts)
                        if (draft == null) scope.launch { snackbar.showSnackbar("Create at least one account first") } else recurrenceEditor = draft
                    }) { Text("+") }
                    else -> Unit
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                editor is SoldiEditor.Transaction -> {
                    val current = editor as SoldiEditor.Transaction
                    TransactionEditorV2(
                        state = current,
                        accounts = accounts,
                        people = people,
                        places = places,
                        tags = tags,
                        existingAttachments = existingAttachments,
                        ownedItems = currentOwnedItems,
                        onBack = {
                            if (!busy && editor?.session === current.session) {
                                editor = null
                                pendingBankingSuggestion = null
                            }
                        },
                        onChange = { if (!busy && editor?.session === current.session) editor = it },
                        onSwitchToTransfer = {
                            if (!busy && editor?.session === current.session) {
                                editor = SoldiEditor.Transfer(defaultTransfer(accounts))
                            }
                        },
                        onRequestNotifications = ::requestNotifications,
                        onDeleteAttachment = { attachment -> runAction { capsule.deleteAttachment(attachment.id) } },
                        onTrackOwnedItem = { name ->
                            val transactionId = current.draft.id
                            if (transactionId != null) runAction {
                                capsule.trackOwnedItem(
                                    transactionId,
                                    name,
                                    preferredTransactionPhoto(existingAttachments)?.id,
                                )
                            }
                        },
                        onRemoveOwnedItem = { item -> runAction { capsule.removeOwnedItem(item.uuid) } },
                        saving = busy,
                        onSave = save@{ draft, recurrence, pendingAttachments, saveAndNew, createSinceWhen, selectedSourceId ->
                            if (editor?.session !== current.session) return@save
                            val bankingSuggestion = pendingBankingSuggestion
                            runAction {
                                val signed = draft.copy(amount = signedAmount(draft.amount, current.kind))
                                val saved = if (bankingSuggestion != null) {
                                    try { bankingRepository.saveSuggestion(bankingSuggestion, signed, recurrence, pendingAttachments, capsule) }
                                    catch (error: IllegalArgumentException) { throw IllegalStateException(bankingSuggestionExpiredMessage, error) }
                                } else capsule.saveTransactionFromEditor(signed, recurrence, pendingAttachments)
                                if (editor?.session === current.session) {
                                    pendingBankingSuggestion = null
                                    editor = if (saveAndNew) SoldiEditor.Transaction(defaultTransaction(accounts), current.kind) else null
                                }
                                afterMovementSaved("Transaction saved. Could not update its reminder.") {
                                    FinanceReminderScheduler.reschedule(context.applicationContext)
                                }
                                if (createSinceWhen) {
                                    afterMovementSaved("Transaction saved. Could not open the counter.") {
                                        SoldiTransactionHubAdapter(context).sinceWhenSource(saved.uuid)
                                            ?.let { context.launchSinceWhenCreate(it, selectedSourceId) }
                                    }
                                }
                            }
                        },
                    )
                }

                editor is SoldiEditor.Transfer -> {
                    val current = editor as SoldiEditor.Transfer
                    TransferEditorV2(
                        state = current.state,
                        session = current.session,
                        accounts = accounts,
                        people = people,
                        tags = tags,
                        existingAttachments = existingAttachments,
                        onBack = { if (!busy && editor?.session === current.session) editor = null },
                        onChange = { change -> if (!busy) editor = current.updateIfActive(editor, change) },
                        onRequestNotifications = ::requestNotifications,
                        onDeleteAttachment = { attachment -> runAction { capsule.deleteAttachment(attachment.id) } },
                        saving = busy,
                        onSave = save@{ state, recurrence, pendingAttachments ->
                            if (editor?.session !== current.session) return@save
                            runAction {
                                capsule.saveTransferFromEditor(
                                    TransferDraft(
                                        transferId = state.transferId,
                                        title = state.title,
                                        sourceAccountId = requireNotNull(state.sourceAccountId),
                                        targetAccountId = requireNotNull(state.targetAccountId),
                                        sourceAmount = state.sourceAmount,
                                        targetAmount = state.targetAmount,
                                        quotedRate = state.quotedRate.takeIf(String::isNotBlank),
                                        feeAmount = state.feeAmount.takeIf(String::isNotBlank),
                                        feeCurrency = state.feeCurrency.takeIf(String::isNotBlank),
                                        notes = state.notes,
                                        tags = state.tags,
                                        personId = state.personId,
                                        category = state.category,
                                        occurredAt = state.occurredAt,
                                        reminderAt = state.reminderAt,
                                        contextRefs = state.contextRefs,
                                    ),
                                    recurrence,
                                    pendingAttachments,
                                )
                                if (editor?.session === current.session) editor = null
                                afterMovementSaved("Transfer saved. Reminder update failed.") {
                                    FinanceReminderScheduler.reschedule(context.applicationContext)
                                }
                            }
                        },
                    )
                }

                searchOpen -> {
                    SoldiSearchScreen(
                        mode = globalSearchMode,
                        query = globalSearchQuery,
                        onQueryChange = { globalSearchQuery = it },
                        rows = transactions,
                        accounts = accounts,
                        tagsByTransaction = tagsByTransaction,
                        attachments = allAttachments,
                        photoSearchEntries = photoSearchEntries,
                        ownedItems = ownedItems,
                        semanticMatches = liveSemanticMatches,
                        objectMatches = objectMatches,
                        onBack = {
                            if (globalSearchMode == SoldiSearchMode.PHOTOS || globalSearchMode == SoldiSearchMode.OBJECT) {
                                globalSearchMode = SoldiSearchMode.SEARCH
                            } else {
                                searchOpen = false
                            }
                        },
                        onPhotos = { globalSearchMode = SoldiSearchMode.PHOTOS },
                        onFindObject = { if (!semanticBusy) findObjectDialog = true },
                        onSearchMode = { globalSearchMode = SoldiSearchMode.SEARCH },
                        onOpenTransaction = ::openTransaction,
                        facetIndex = facetIndex,
                        onFacet = { selectedFacet = it },
                        onBrowseFacets = { browseFacets = true },
                    )
                }

                recurrenceEditor != null -> {
                    RecurrenceEditorV2(
                        value = recurrenceEditor!!,
                        accounts = accounts,
                        people = people,
                        tags = tags,
                        onChange = { if (!busy) recurrenceEditor = it },
                        onBack = { if (!busy) recurrenceEditor = null },
                        onRequestNotifications = ::requestNotifications,
                        onSave = {
                            runAction {
                                capsule.saveRecurrence(recurrenceEditor!!)
                                capsule.materializeDueRecurrences()
                                FinanceReminderScheduler.reschedule(context.applicationContext)
                                recurrenceEditor = null
                            }
                        },
                    )
                }

                accountEditor != null -> {
                    AccountEditorV2(
                        value = accountEditor!!,
                        onChange = { if (!busy) accountEditor = it },
                        onBack = { if (!busy) accountEditor = null },
                        onSave = { runAction { capsule.saveAccount(accountEditor!!); accountEditor = null } },
                    )
                }

                receiptDraft != null -> {
                    ReceiptImportScreen(
                        draft = receiptDraft!!,
                        products = products,
                        accounts = accounts,
                        chatGptEnabled = receiptPreferences.chatGptEnabled(),
                        busy = busy,
                        onChange = { if (!busy) receiptDraft = it },
                        onSave = save@{
                            val draft = receiptDraft ?: return@save
                            runAction {
                                val imported = capsule.importReceipt(
                                    FinanceReceiptImport(
                                        merchant = draft.merchant,
                                        occurredAt = receiptOccurredAt(draft.dateTime),
                                        currency = draft.currency,
                                        accountId = draft.accountId,
                                        total = requireNotNull(draft.total) { "Enter the total charged" },
                                        items = draft.lines.filter { it.include }.map { line ->
                                            FinanceReceiptImportItem(line.rawDescription, line.description, line.productId, line.totalPrice, line.quantity)
                                        },
                                    ),
                                )
                                if (receiptDraft === draft) receiptDraft = null
                                afterMovementSaved(receiptAliasesFailedMessage) { aliases.rememberAll(imported) }
                            }
                        },
                    )
                }

                bottom == BottomDestination.CARDS -> CardsScreen(capsule, accounts, archive, onFacet = { selectedFacet = it })
                bottom == BottomDestination.ACCOUNTS -> AccountsScreenV2(
                    accounts,
                    displayBalances,
                    { accountEditor = it },
                    { account, included -> runAction { capsule.setIncluded(account.id, included) } },
                    onFacet = { selectedFacet = it },
                )

                bottom == BottomDestination.CATEGORIES -> CategoriesScreenV2(transactions, facetIndex) { selectedFacet = it }

                bottom == BottomDestination.RECURRENCES -> RecurrencesScreenV2(
                    recurrences = recurrences,
                    onFacet = { selectedFacet = it },
                    nextOccurrence = { capsule.nextOccurrence(it) },
                    onEdit = { rule -> runAction {
                        recurrenceEditor = rule.toDraft(capsule.recurrenceTags(rule.id), capsule.contextRefs("recurrence", rule.id))
                    } },
                    onToggle = { rule, enabled -> runAction {
                        capsule.setRecurrenceEnabled(rule.id, enabled)
                        FinanceReminderScheduler.reschedule(context.applicationContext)
                    } },
                    onChangeNextAmount = { rule, date, amount, targetAmount, editScope -> runAction {
                        capsule.editRecurrenceAmount(rule.id, date, amount, targetAmount, editScope)
                    } },
                )

                bottom == BottomDestination.GMAIL -> GmailReceiptsScreen(accounts, transactions)

                bottom == BottomDestination.SUBSCRIPTIONS -> PlaySubscriptionsCapsule.Screen(::requestNotifications)

                bottom == BottomDestination.BANKS -> BankingScreen(
                    repository = bankingRepository,
                    localAccounts = accounts,
                    localRows = transactions,
                    onCreateAccount = { capsule.saveAccount(it) },
                    onSuggestion = { suggestion ->
                        pendingBankingSuggestion = suggestion
                        editor = suggestion.toEditor()
                    },
                    onRequestNotifications = ::requestNotifications,
                    archive = archive,
                    onArchiveChanged = { archiveRevision++ },
                    facetIndex = facetIndex,
                    onFacet = { selectedFacet = it },
                    onBrowseFacets = { browseFacets = true },
                )

                else -> when (tab) {
                    SoldiTab.TRANSACTIONS -> TransactionsScreenV2(
                        month,
                        { month = it },
                        accounts,
                        transactions,
                        transfers,
                        macros,
                        tagsByTransaction,
                        photoByTransaction,
                        photosByProduct,
                        viewOptions,
                        ::openTransaction,
                        { transfer, source, target -> runAction {
                            editor = SoldiEditor.Transfer(transferState(
                                transfer, source, target, tagsByTransaction[source.value.id].orEmpty(),
                                capsule.contextRefs("transaction", source.value.uuid),
                            ))
                        } },
                        { editor = SoldiEditor.Transaction(defaultTransaction(accounts), EntryKind.EXPENSE) },
                        { editor = SoldiEditor.Transaction(defaultTransaction(accounts), EntryKind.INCOME) },
                        { editor = SoldiEditor.Transfer(defaultTransfer(accounts)) },
                        bankingMetadata = ledgerBankingMetadata,
                        facetIndex = facetIndex,
                        onFacet = { selectedFacet = it },
                        onBrowseFacets = { browseFacets = true },
                        onCreateSinceWhen = { row -> runAction {
                            val source = SoldiTransactionHubAdapter(context.applicationContext)
                                .sinceWhenSource(row.value.uuid)
                            if (source != null && source.timestampSources.isNotEmpty()) {
                                context.reviewSinceWhenCreate(source)
                            }
                        } },
                    )
                    SoldiTab.OVERVIEW -> OverviewScreenV2(month, accounts, transactions.map { it.value }, projected, transfers, viewOptions.ignoreTransfers, displayBalances)
                    SoldiTab.STATISTICS -> StatisticsScreenV2(month, transactions, transfers, tagsByTransaction)
                    SoldiTab.CHARTS -> ChartsScreenV2(month, transactions, transfers)
                    SoldiTab.CALENDAR -> CalendarScreenV2(month, { month = it }, accounts, transactions, projected, transfers)
                }
            }

            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        }
    }

    if (browseFacets) SoldiFacetBrowser(facetIndex.catalog(), onSelect = { browseFacets = false; selectedFacet = it }, onDismiss = { browseFacets = false })
    selectedFacet?.let { facet ->
        SoldiFacetResults(facet, facetIndex, transactions, archive, ::openTransaction, onSelectFacet = { selectedFacet = it }, onDismiss = { selectedFacet = null })
    }

    }
    if (showViewOptions) {
        ViewOptionsDialog(viewOptions, { viewOptions = it; prefs.save(it) }, { showViewOptions = false })
    }

    if (findObjectDialog) {
        AlertDialog(
            onDismissRequest = { findObjectDialog = false },
            title = { Text("Find This Object") },
            text = { Text("Take a photo or choose an image. You will see up to 10 possible matches; the result is not treated as a certain identification.") },
            confirmButton = {
                TextButton(onClick = {
                    findObjectDialog = false
                    findObjectCamera.launch(null)
                }) { Text("Fotocamera") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { findObjectDialog = false }) { Text("Cancel") }
                    TextButton(onClick = {
                        findObjectDialog = false
                        findObjectGallery.launch("image/*")
                    }) { Text("Galleria") }
                }
            },
        )
    }

    if (showMore) {
        AlertDialog(
            onDismissRequest = { showMore = false },
            title = { Text("Other") },
            text = {
                Column {
                    ListItem(
                        headlineContent = { Text("Importa scontrino") },
                        supportingContent = { Text("OCR separated from the manual creation of the transaction") },
                        modifier = Modifier.clickable { showMore = false; receiptLauncher.launch("image/*") },
                    )
                    ListItem(headlineContent = { Text("Gmail and reconciliation") }, modifier = Modifier.clickable { showMore = false; bottom = BottomDestination.GMAIL })
                    ListItem(headlineContent = { Text("Google Play subscriptions") }, modifier = Modifier.clickable { showMore = false; bottom = BottomDestination.SUBSCRIPTIONS })
                    ListItem(headlineContent = { Text("Display Options") }, modifier = Modifier.clickable { showMore = false; showViewOptions = true })
                    ListItem(
                        headlineContent = { Text("History / Search") },
                        supportingContent = { Text("Changes recorded in Finance") },
                        modifier = Modifier.clickable {
                            showMore = false
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, HubDeepLinkContract.moduleHistoryUri("soldi")).setPackage(context.packageName),
                            )
                        },
                    )
                    ListItem(headlineContent = { Text("New transfer") }, modifier = Modifier.clickable { showMore = false; editor = SoldiEditor.Transfer(defaultTransfer(accounts)) })
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.banking_title)) },
                        supportingContent = { Text(stringResource(R.string.banking_menu_summary)) },
                        modifier = Modifier.clickable { showMore = false; bottom = BottomDestination.BANKS },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showMore = false }) { Text("Close") } },
        )
    }
}

@Composable
private fun rememberFinanceAttachments(capsule: FinanceCapsule, transactionId: Long?): List<FinanceAttachment> {
    if (transactionId == null) return emptyList()
    val flow = remember(transactionId) { capsule.attachments(transactionId) }
    val rows by flow.collectAsState(emptyList())
    return rows
}

@Composable
private fun ManagementTopBar(title: String, onHome: () -> Unit, onMore: () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onHome) { Text("‹") }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onMore) { Text("⋮") }
        }
        HorizontalDivider()
    }
}
