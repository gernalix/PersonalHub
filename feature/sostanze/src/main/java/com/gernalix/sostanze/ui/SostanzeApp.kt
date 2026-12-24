@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package com.gernalix.sostanze.ui

import com.gernalix.personalhub.core.ui.reviewSinceWhenCreate

import androidx.core.content.edit
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableDoubleStateOf
import android.Manifest
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gernalix.personalhub.core.ui.HubFeedback
import com.gernalix.personalhub.core.ui.HubFeedbackHost
import com.gernalix.personalhub.core.ui.HubTimeFormat
import com.gernalix.sostanze.R
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceTypes
import com.gernalix.sostanze.data.doseNumber
import com.gernalix.sostanze.data.totalDose
import com.gernalix.sostanze.hub.loadSubstanceValues
import com.gernalix.sostanze.hub.interactionInterval
import com.gernalix.sostanze.hub.substanceRef
import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.IntakeEditOutcome
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTagEdit
import com.gernalix.sostanze.data.StockOutcome
import com.gernalix.sostanze.data.PrescriptionEntity
import com.gernalix.sostanze.data.PrescriptionDraft
import com.gernalix.sostanze.data.PrescriptionEditOutcome
import com.gernalix.sostanze.data.InteractionRuleEntity
import com.gernalix.sostanze.data.DoctorChoice
import com.gernalix.sostanze.data.CostChoice
import com.gernalix.sostanze.domain.DoseButtonState
import com.gernalix.sostanze.domain.DoseSection
import com.gernalix.sostanze.domain.SostanzeEngine
import com.gernalix.sostanze.domain.SubstancePlan
import com.gernalix.sostanze.notifications.SostanzeRandomAlertStore
import com.gernalix.sostanze.notifications.SostanzeRandomAlertWindow
import com.gernalix.sostanze.hub.SubstanceHubAdapter
import com.gernalix.personalhub.contracts.database.HubDeepLinkContract
import com.gernalix.personalhub.contracts.database.HubTagEntity
import com.gernalix.personalhub.contracts.database.HubTagNamespaces
import com.gernalix.personalhub.contracts.database.SinceWhenSourceDescriptor
import com.gernalix.personalhub.contracts.database.SinceWhenTimestampSource
import com.gernalix.personalhub.core.ui.SinceWhenCreationControl
import com.gernalix.personalhub.core.ui.launchSinceWhenCreate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class AppTab {
    Home,
    Stock,
    Prescriptions,
    Interactions,
}

@Composable
fun SostanzeApp(initialSubstanceId: Long? = null, viewModel: SostanzeViewModel = viewModel(), initialIntakeId: Long? = null,
    initialPrescriptionId: Long? = null, initialEdit: Boolean = false) {
    var selectedRule by remember { mutableStateOf<String?>(null) }
    HubValueHost(load = { loadSubstanceValues(it) }, onOpen = { ref ->
        if (ref.moduleId == "substances" && ref.entityKind == "interaction_rule") {
            selectedRule = ref.canonicalId
            true
        } else false
    }) {
        SubstanceContent(initialSubstanceId, viewModel, initialIntakeId, initialPrescriptionId, initialEdit, selectedRule) {
            selectedRule = null
        }
    }
}

@Composable
private fun SubstanceContent(initialSubstanceId: Long?, viewModel: SostanzeViewModel, initialIntakeId: Long?,
    initialPrescriptionId: Long?, initialEdit: Boolean, selectedRule: String?, onRuleOpened: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var linkedIntake by remember(initialIntakeId) { mutableStateOf<com.gernalix.sostanze.data.IntakeHubView?>(null) }
    LaunchedEffect(initialIntakeId) {
        val id = initialIntakeId ?: return@LaunchedEffect
        linkedIntake = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.gernalix.personalhub.core.database.PersonalHubDatabase.get(context).dao().intakeHubViews(listOf(id)).singleOrNull()
        }
    }
    linkedIntake?.let { record ->
        val row = HistoryUi(record.intake, record.substanceName)
        if (initialEdit) {
            IntakeEditDialog(row, { linkedIntake = null }) { timestamp, dose, complete ->
                viewModel.editIntake(row.intake, timestamp, dose, complete)
            }
        } else {
        AlertDialog(
            onDismissRequest = { linkedIntake = null },
            title = { Text(stringResource(com.gernalix.personalhub.core.ui.R.string.history_intake_detail,record.substanceName)) },
            text = { Column(Modifier.testTag("intake-detail").verticalScroll(rememberScrollState())) {
                Text(formatDateTime(row.timestampMs),Modifier.testTag("intake-detail-time"))
                val owner = substanceRef("intake", row.id)
                HubValueText(row.doseText, LocalHubValues.current.index.field(owner, "dose"), described = true)
                HubRecordTags(owner)
                HubRelatedFields(owner, expanded = true)
            } },
            confirmButton = { TextButton(onClick = { linkedIntake = null }) { Text(stringResource(R.string.close)) } },
        )
        }
    }
    val substanceNames = state.substances.map { it.id to it.name }
    var sinceWhenSources by remember(context, substanceNames) {
        mutableStateOf<Map<Long, SinceWhenSourceDescriptor>>(emptyMap())
    }
    LaunchedEffect(context, substanceNames) {
        if (substanceNames.isNotEmpty()) {
            sinceWhenSources = SubstanceHubAdapter(context.applicationContext).sinceWhenSources()
                .filterValues { it.timestampSources.isNotEmpty() }
        }
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        viewModel.loadSecondaryState()
    }
    val tabPreferences = remember(context) { com.gernalix.sostanze.hub.SubstancesBackupSettings.tabs(context) }
    var tab by rememberSaveable {
        mutableStateOf(
            runCatching { AppTab.valueOf(tabPreferences.getString("last_tab", AppTab.Home.name)!!) }
                .getOrDefault(AppTab.Home)
        )
    }
    var homeQuery by rememberSaveable { mutableStateOf("") }
    var homeTagIds by rememberSaveable { mutableStateOf<Set<String>>(emptySet()) }
    var homeNoTags by rememberSaveable { mutableStateOf(false) }
    var stockQuery by rememberSaveable { mutableStateOf("") }
    var editingSubstance by remember { mutableStateOf<SubstanceEntity?>(null) }
    var deleteSubstance by remember { mutableStateOf<SubstanceEntity?>(null) }
    var historySubstanceId by rememberSaveable { mutableStateOf<Long?>(null) }
    var stockDialog by remember { mutableStateOf<SubstanceEntity?>(null) }
    var creatingPrescription by remember { mutableStateOf(false) }
    var prescriptionInitialName by remember { mutableStateOf("") }
    var editingPrescription by remember { mutableStateOf<PrescriptionUi?>(null) }
    var initialPrescriptionHandled by rememberSaveable(initialPrescriptionId) { mutableStateOf(false) }
    LaunchedEffect(initialPrescriptionId, state.prescriptions) {
        if (!initialPrescriptionHandled && initialPrescriptionId != null) {
            state.prescriptions.firstOrNull { it.prescription.id == initialPrescriptionId }?.let {
                initialPrescriptionHandled = true
                editingPrescription = it
            }
        }
    }
    var customDoseFor by remember { mutableStateOf<SubstancePlan?>(null) }
    var editingHistory by remember { mutableStateOf<HistoryUi?>(null) }
    var deletingHistory by remember { mutableStateOf<HistoryUi?>(null) }
    var interactionDialog by remember { mutableStateOf<SubstanceEntity?>(null) }
    var interactionRuleDraft by remember { mutableStateOf<InteractionRuleEntity?>(null) }
    LaunchedEffect(selectedRule, state.interactionRules) {
        if (selectedRule != null) {
            val rule = state.interactionRules.firstOrNull { it.canonicalId == selectedRule } ?: return@LaunchedEffect
            interactionRuleDraft = rule
            interactionDialog = state.substances.firstOrNull { it.id == rule.sourceSubstanceId }
            onRuleOpened()
        }
    }
    var randomAlertDialog by remember { mutableStateOf<SubstanceEntity?>(null) }
    var handledInitialSubstanceId by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(initialSubstanceId, state.substances) {
        val id = initialSubstanceId ?: return@LaunchedEffect
        if (handledInitialSubstanceId == id) return@LaunchedEffect
        state.substances.firstOrNull { it.id == id }?.let {
            editingSubstance = it
            handledInitialSubstanceId = id
        }
    }
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val resources by rememberUpdatedState(LocalResources.current)
    val recordedMessage = stringResource(R.string.recorded)
    val counterErrorMessage = stringResource(com.gernalix.personalhub.core.ui.R.string.since_when_editor_save_error)

    Scaffold(
        snackbarHost = { HubFeedbackHost(snackbarHostState) },
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name)) },
                    actions = {
                        TextButton(
                            onClick = {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, HubDeepLinkContract.moduleHistoryUri("substances")).setPackage(context.packageName),
                                )
                            },
                        ) {
                            Text("🔍")
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            IconButton(onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                                Text(stringResource(R.string.notifications_short))
                            }
                        }
                    }
                )
                PrimaryScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 8.dp) {
                    AppTab.values().forEach { item ->
                        Tab(
                            selected = tab == item,
                            onClick = { tab = item; tabPreferences.edit { putString("last_tab", item.name)} },
                            text = { Text(tabTitle(item), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
            }
        },
        floatingActionButton = {
                FloatingActionButton(onClick = {
                    when (tab) {
                        AppTab.Home -> editingSubstance = viewModel.defaultNewSubstance()
                        AppTab.Stock -> state.substances.firstOrNull { !it.archived }?.let { stockDialog = it }
                        AppTab.Prescriptions -> { prescriptionInitialName = ""; creatingPrescription = true }
                        AppTab.Interactions -> state.substances.firstOrNull { !it.archived }?.let { interactionRuleDraft = null; interactionDialog = it }
                    }
                }) { Text("+", style = MaterialTheme.typography.titleLarge) }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                AppTab.Home -> HomeScreen(
                    substancesById = state.substances.associateBy { it.id },
                    states = state.doseStates.filter { dose ->
                        val assigned = state.tagsBySubstance[dose.substance.id].orEmpty().mapTo(mutableSetOf()) { it.id }
                        dose.substance.name.contains(homeQuery, true) &&
                            (homeTagIds.isEmpty() || assigned.containsAll(homeTagIds)) &&
                            (!homeNoTags || assigned.isEmpty())
                    },
                    macros = state.macros,
                    query = homeQuery,
                    onQueryChange = { homeQuery = it },
                    tags = state.tags,
                    selectedTagIds = homeTagIds,
                    noTags = homeNoTags,
                    onToggleTag = { id -> homeTagIds = if (id in homeTagIds) homeTagIds - id else homeTagIds + id; homeNoTags = false },
                    onToggleNoTags = { homeNoTags = !homeNoTags; if (homeNoTags) homeTagIds = emptySet() },
                    onChooseDose = { customDoseFor = it },
                    onRecord = { substance ->
                        val successMessage = successRecordedMessage(recordedMessage, substance.name)
                        viewModel.recordIntake(substance.id) { outcome, token ->
                            if (outcome is IntakeOutcome.Recorded) {
                                HubFeedback.makeText(context, successMessage, Toast.LENGTH_SHORT).show()
                            } else {
                                scope.launch {
                                    val message = resources.getString(outcome.errorText())
                                    snackbarHostState.showSnackbar(message)
                                }
                            }
                        }
                    },
                    onMacro = { macro ->
                        val successMessage = successRecordedMessage(recordedMessage, macro.macro.name)
                        viewModel.recordMacro(macro.macro.id) { outcomes, token ->
                            if (token != null && outcomes.any { it is IntakeOutcome.Recorded }) {
                                HubFeedback.makeText(context, successMessage, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onUndo = viewModel::undoLastIntake,
                    onEdit = { editingSubstance = it },
                    onRestore = viewModel::restoreSubstance,
                    onStock = { stockDialog = it },
                    onHistory = { historySubstanceId = it.id },
                    onRandomAlerts = { randomAlertDialog = it },
                    sinceWhenSources = sinceWhenSources,
                    onCreateSinceWhen = { id ->
                        sinceWhenSources[id]?.let { source ->
                            context.reviewSinceWhenCreate(source)
                        }
                    },
                )
                AppTab.Stock -> StockScreen(
                    rows = state.stockRows.filter { it.substance.name.contains(stockQuery, true) },
                    query = stockQuery,
                    onQueryChange = { stockQuery = it },
                    onAdjust = { stockDialog = it },
                )
                AppTab.Prescriptions -> PrescriptionScreen(
                    substances = state.substances.filter { !it.archived },
                    rows = state.prescriptions,
                    onAdd = { prescriptionInitialName = it.name; creatingPrescription = true },
                    onEdit = { editingPrescription = it },
                    onDelete = { viewModel.deletePrescription(it.prescription.id) },
                )
                AppTab.Interactions -> InteractionScreen(
                    substances = state.substances.filter { !it.archived },
                    states = state.doseStates,
                    rules = state.interactionRules,
                    onAddRule = { interactionRuleDraft = null; interactionDialog = it },
                    onEditRule = { rule ->
                        interactionRuleDraft = rule
                        interactionDialog = state.substances.firstOrNull { it.id == rule.sourceSubstanceId }
                    },
                    onDeleteRule = viewModel::deleteInteraction,
                )
            }
        }
    }

    editingSubstance?.let { draft ->
        SubstanceDialog(
            initial = draft,
            initialTags = state.tagsBySubstance[draft.id].orEmpty().filter { it.namespace == HubTagNamespaces.SUBSTANCES },
            onDismiss = { editingSubstance = null },
            onDelete = if (draft.id == 0L) null else ({ deleteSubstance = draft }),
            onSave = { substance, tags, preserveCurrentStock, createSinceWhen, selectedSourceId, onResult ->
                viewModel.saveSubstance(draft, substance, tags, preserveCurrentStock) { outcome ->
                    onResult(outcome)
                    if (outcome is SubstanceSaveOutcome.Saved && editingSubstance === draft) {
                        editingSubstance = null
                        if (createSinceWhen) scope.launch {
                            val source = SubstanceHubAdapter(context.applicationContext).sinceWhenSources(outcome.id)[outcome.id]
                                ?.takeIf { it.timestampSources.isNotEmpty() }
                            if (source != null) context.launchSinceWhenCreate(source, selectedSourceId)
                            else snackbarHostState.showSnackbar(counterErrorMessage)
                        }
                    }
                }
            }
        )
    }
    stockDialog?.let { substance ->
        StockAdjustDialog(
            substance = substance,
            onDismiss = { stockDialog = null },
            onSave = { delta, note, onResult ->
                viewModel.adjustStock(substance, delta, note, onResult)
            }
        )
    }
    if (creatingPrescription) {
        PrescriptionCreateDialog(
            initialName = prescriptionInitialName,
            suggestions = state.substances.map { it.name }.distinct(),
            loadPreviousPrescription = viewModel::prescriptionPrefill,
            searchDoctors = viewModel::doctorChoices,
            searchCosts = viewModel::costChoices,
            onDismiss = { creatingPrescription = false },
            onSave = viewModel::createPrescription,
        )
    }
    editingPrescription?.let { row ->
        PrescriptionEditDialog(
            row = row,
            searchDoctors = viewModel::doctorChoices,
            searchCosts = viewModel::costChoices,
            onDismiss = { editingPrescription = null },
            onSave = viewModel::editPrescription,
        )
    }
    customDoseFor?.let { substance ->
        CustomDoseDialog(substance, onDismiss = { customDoseFor = null }) { dose, requestId, complete ->
            viewModel.recordChosenDose(substance.id, dose, substance.doseUnit, requestId) { outcome ->
                complete(outcome)
                if (outcome is IntakeOutcome.Recorded) {
                    HubFeedback.makeText(context, successRecordedMessage(recordedMessage,
                        "${substance.name} · ${dose.doseNumber()} ${substance.doseUnit}"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    editingHistory?.let { row ->
        IntakeEditDialog(row, { editingHistory = null }) { timestamp, dose, complete ->
            viewModel.editIntake(row.intake, timestamp, dose, complete)
        }
    }
    deletingHistory?.let { row ->
        AlertDialog(
            onDismissRequest = { deletingHistory = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(row.substanceName) },
            confirmButton = { Button(modifier = Modifier.testTag("intake-delete-confirm"), onClick = { viewModel.deleteIntake(row.id); deletingHistory = null }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deletingHistory = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    interactionDialog?.let { source ->
        InteractionRuleDialog(
            source = source,
            initial = interactionRuleDraft,
            onDismiss = { interactionDialog = null; interactionRuleDraft = null },
            onSave = { before, after ->
                viewModel.saveAllFutureInteraction(interactionRuleDraft?.id ?: 0, source.id, before, after)
                interactionDialog = null
                interactionRuleDraft = null
            }
        )
    }
    randomAlertDialog?.let { substance ->
        SubstanceRandomAlertDialog(
            substance = substance,
            onDismiss = { randomAlertDialog = null },
            onSave = { enabled, count, window, onSaved ->
                viewModel.saveRandomAlerts(substance, enabled, count, window, onSaved)
            },
        )
    }
    historySubstanceId?.let { id ->
        val name = state.substances.firstOrNull { it.id == id }?.name.orEmpty()
        var limit by rememberSaveable(id) { mutableIntStateOf(INTAKES_PAGE_SIZE) }
        val intakes by remember(viewModel, id, limit) {
            viewModel.observeIntakes(id, limit + 1)
        }.collectAsState(initial = emptyList())
        SubstanceHistoryDialog(
            title = name,
            rows = remember(intakes, name, limit) { intakes.take(limit).map { HistoryUi(it, name) } },
            onMore = if (intakes.size > limit) ({ limit += INTAKES_PAGE_SIZE }) else null,
            onDismiss = { historySubstanceId = null },
            onEdit = { editingHistory = it },
            onDelete = { deletingHistory = it },
        )
    }
    deleteSubstance?.let { substance ->
        ConfirmDeleteDialog(
            name = substance.name,
            onDismiss = { deleteSubstance = null },
            onConfirm = {
                viewModel.archiveSubstance(substance.id)
                deleteSubstance = null
                editingSubstance = null
            }
        )
    }
}

@Composable
private fun tabTitle(tab: AppTab): String = when (tab) {
    AppTab.Home -> stringResource(R.string.tab_home)
    AppTab.Stock -> stringResource(R.string.tab_stock)
    AppTab.Prescriptions -> stringResource(R.string.tab_prescriptions)
    AppTab.Interactions -> stringResource(R.string.tab_interactions)
}

@Composable
internal fun HomeScreen(
    substancesById: Map<Long, SubstanceEntity>,
    states: List<DoseButtonState>,
    macros: List<MacroUi>,
    query: String,
    onQueryChange: (String) -> Unit,
    tags: List<com.gernalix.personalhub.contracts.database.HubTagEntity>,
    selectedTagIds: Set<String>,
    noTags: Boolean,
    onToggleTag: (String) -> Unit,
    onToggleNoTags: () -> Unit,
    onRecord: (SubstancePlan) -> Unit,
    onChooseDose: (SubstancePlan) -> Unit,
    onMacro: (MacroUi) -> Unit,
    onUndo: (Long) -> Unit,
    onEdit: (SubstanceEntity) -> Unit,
    onRestore: (Long) -> Unit,
    onStock: (SubstanceEntity) -> Unit,
    onHistory: (SubstanceEntity) -> Unit,
    onRandomAlerts: (SubstanceEntity) -> Unit,
    sinceWhenSources: Map<Long, SinceWhenSourceDescriptor>,
    onCreateSinceWhen: (Long) -> Unit,
) {
    val sections = listOf(
        DoseSection.DUE_TODAY to stringResource(R.string.section_due_today),
        DoseSection.TAKEN to stringResource(R.string.section_taken),
        DoseSection.LATER to stringResource(R.string.section_later),
        DoseSection.BLOCKED to stringResource(R.string.section_blocked),
        DoseSection.PRN to stringResource(R.string.section_prn),
        DoseSection.ARCHIVED to stringResource(R.string.archive),
    )
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            SearchBox(query = query, onQueryChange = onQueryChange)
        }
        if (tags.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = noTags, onClick = onToggleNoTags, label = { Text("No tags") })
                tags.filterNot { it.archived }.forEach { tag ->
                    FilterChip(selected = tag.id in selectedTagIds, onClick = { onToggleTag(tag.id) }, label = { Text(tag.name) })
                }
            }
        }
        if (macros.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                SectionTitle(stringResource(R.string.section_macros))
            }
            items(macros, key = { "macro-${it.macro.id}" }) { macro ->
                MacroButton(macro = macro, onClick = { onMacro(macro) })
            }
        }
        sections.forEach { (section, title) ->
            val sectionItems = states.filter { it.section == section }
            if (sectionItems.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    SectionTitle(title = title)
                }
                items(sectionItems, key = { "dose-${it.substance.id}" }) { state ->
                    // Use the actual Room snapshot, including canonical identity, for optimistic edits.
                    val entity = substancesById[state.substance.id] ?: return@items
                    DoseActionButton(
                        state = state,
                        onRecord = { onRecord(state.substance) },
                        onChooseDose = { onChooseDose(state.substance) },
                        onUndo = { onUndo(state.substance.id) },
                        onEdit = { onEdit(entity) },
                        onRestore = { onRestore(state.substance.id) },
                        onStock = { onStock(entity) },
                        onHistory = { onHistory(entity) },
                        onRandomAlerts = { onRandomAlerts(entity) },
                        onCreateSinceWhen = if (state.substance.id in sinceWhenSources) {
                            { onCreateSinceWhen(state.substance.id) }
                        } else null,
                    )
                }
            }
        }
    }
}

internal fun successRecordedMessage(pattern: String, title: String): String = pattern.format(title)

@Composable
private fun DoseActionButton(
    state: DoseButtonState,
    onRecord: () -> Unit,
    onChooseDose: () -> Unit,
    onUndo: () -> Unit,
    onEdit: () -> Unit,
    onRestore: () -> Unit,
    onStock: () -> Unit,
    onHistory: () -> Unit,
    onRandomAlerts: () -> Unit,
    onCreateSinceWhen: (() -> Unit)?,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var pulse by remember { mutableStateOf(false) }
    LaunchedEffect(pulse) {
        if (pulse) {
            delay(160)
            pulse = false
        }
    }
    val next = state.nextIdealMs?.let { formatTime(it) } ?: "-"
    val blocked = state.section == DoseSection.BLOCKED
    val baseColor = when {
        blocked -> MaterialTheme.colorScheme.errorContainer
        state.section == DoseSection.PRN -> MaterialTheme.colorScheme.tertiaryContainer
        state.section == DoseSection.TAKEN -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val color by animateColorAsState(if (pulse) MaterialTheme.colorScheme.secondaryContainer else baseColor, label = "dose-pulse")
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .testTag("substance-dose-${state.substance.id}")
            .combinedClickable(
                enabled = true,
                onClick = {
                    if (state.canRecord) {
                        pulse = true
                        onRecord()
                    }
                },
                onLongClick = onHistory
            ),
        shape = RoundedCornerShape(8.dp),
        color = color,
        tonalElevation = 1.dp,
        border = if (blocked) BorderStroke(1.dp, MaterialTheme.colorScheme.error) else null
    ) {
        Column(Modifier.padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SubstanceName(state.substance.id, state.substance.name, Modifier.weight(1f), MaterialTheme.typography.labelLarge)
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp).testTag("dose-menu-${state.substance.id}")) {
                        Text("...")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.edit)) }, onClick = { menuOpen = false; onEdit() })
                        if (state.section == DoseSection.ARCHIVED) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.restore)) }, onClick = { menuOpen = false; onRestore() })
                        }
                        DropdownMenuItem(text = { Text(stringResource(R.string.stock)) }, onClick = { menuOpen = false; onStock() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.manage_intakes)) }, onClick = { menuOpen = false; onHistory() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.random_alerts_enabled)) }, onClick = { menuOpen = false; onRandomAlerts() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.undo_last_tap)) }, onClick = { menuOpen = false; onUndo() })
                        if (onCreateSinceWhen != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.since_when_create_counter)) },
                                onClick = { menuOpen = false; onCreateSinceWhen() },
                            )
                        }
                    }
                }
            }
            val owner = substanceRef("substance", state.substance.id)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                HubValueText(
                    "${state.substance.dosePerIntake.doseNumber()} ${state.substance.doseUnit}",
                    LocalHubValues.current.index.field(owner, "dose"),
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
                if (state.canRecord) {
                    val description = stringResource(R.string.intake_custom_for, state.substance.name)
                    OutlinedButton(
                        onClick = onChooseDose,
                        modifier = Modifier.testTag("choose-dose-${state.substance.id}")
                            .semantics { contentDescription = description },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) { Text(stringResource(R.string.intake_custom), style = MaterialTheme.typography.labelMedium) }
                }
            }
            HubRecordTags(owner)
            Text(
                if (state.dosesPlannedToday == 0 && !state.substance.prn && !state.substance.archived)
                    stringResource(R.string.no_daily_dose_plan)
                else stringResource(R.string.dose_counter_next, state.dosesDoneToday, state.dosesPlannedToday, next),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (state.blocks.isNotEmpty()) {
                state.blocks.take(2).forEach { active ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("!")
                        val values = LocalHubValues.current
                        val source = values.index.field(substanceRef("substance", active.sourceSubstanceId), "substance")
                        HubLinkedParts(listOf(active.sourceName to values.action(source),
                            " ${SostanzeEngine.countdownText(active.remainingMs)}" to null),
                            style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            } else {
                StockAmount(state.substance.id, state.substance.stockCurrent, state.substance.stockUnit, MaterialTheme.typography.labelSmall)
            }
            HubValueDetails(LocalHubValues.current.index.fields(owner).filter {
                !it.personalTag && it.field !in setOf("substance","stock.unit","dose")
            })
        }
    }
}

@Composable
private fun SubstanceRandomAlertDialog(
    substance: SubstanceEntity,
    onDismiss: () -> Unit,
    onSave: (Boolean, Int, SostanzeRandomAlertWindow, (Boolean) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val initial = remember(substance.id) { SostanzeRandomAlertStore.read(context, substance.id, substance.name) }
    var enabled by rememberSaveable(substance.id) { mutableStateOf(initial.enabled) }
    var count by rememberSaveable(substance.id) { mutableStateOf(initial.count.coerceAtLeast(1).toString()) }
    var window by rememberSaveable(substance.id) { mutableStateOf(initial.window) }
    var saving by remember(substance.id) { mutableStateOf(false) }
    var saveFailed by remember(substance.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.random_alerts_enabled)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(substance.name)
                if (saveFailed) {
                    Text(stringResource(R.string.random_alerts_save_failed), color = MaterialTheme.colorScheme.error)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.random_alerts_enabled))
                    Switch(enabled, { enabled = it }, enabled = !saving)
                }
                if (enabled) {
                    OutlinedTextField(
                        value = count,
                        onValueChange = { count = it.filter(Char::isDigit).take(2) },
                        label = { Text(stringResource(R.string.random_alerts_count)) },
                        singleLine = true,
                        enabled = !saving,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            enabled = !saving,
                            selected = window == SostanzeRandomAlertWindow.HOUR,
                            onClick = { window = SostanzeRandomAlertWindow.HOUR },
                            label = { Text(stringResource(R.string.random_alerts_per_hour)) },
                        )
                        FilterChip(
                            enabled = !saving,
                            selected = window == SostanzeRandomAlertWindow.DAY,
                            onClick = { window = SostanzeRandomAlertWindow.DAY },
                            label = { Text(stringResource(R.string.random_alerts_per_day)) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !saving,
                onClick = {
                    if (!saving) {
                        saving = true
                        saveFailed = false
                        onSave(enabled, count.toIntOrNull()?.coerceAtLeast(0) ?: 0, window) { saved ->
                            saving = false
                            saveFailed = !saved
                            if (saved) onDismiss()
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SubstanceName(id: Long, name: String, modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = androidx.compose.material3.LocalTextStyle.current) {
    androidx.compose.foundation.layout.Box(modifier) {
        HubValueText(name, LocalHubValues.current.index.field(substanceRef("substance", id), "substance"),
            style = style.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, described = true)
    }
}

@Composable
private fun MacroButton(macro: MacroUi, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .combinedClickable(onClick = onClick, onLongClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 1.dp
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            HubRecordTags(substanceRef("macro", macro.macro.canonicalId))
            val macroValue = HubValue("macro", macro.macro.name, substanceRef("macro", macro.macro.canonicalId))
            val values = LocalHubValues.current.index
            HubValueText(macro.macro.name, macroValue, described = true, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
            HubValueLine(macro.items.map { item ->
                values.field(substanceRef("substance", item.id), "substance") ?: HubValue("name", item.name)
            }, separator = ", ", style = MaterialTheme.typography.labelSmall, maxLines = 2)
            if (values.repeated(macroValue)) TextButton(onClick = onClick) { Text(stringResource(R.string.linked_run_macro)) }
        }
    }
}

@Composable
private fun StockAmount(id: Long, quantity: Double, stockUnit: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium) {
    val values = LocalHubValues.current
    val unit = values.index.field(substanceRef("substance", id),"stock.unit")
    HubLinkedParts(listOf(quantity.stockNumber() + " " to null, stockUnit to values.action(unit)),style = style)
}

@Composable
private fun StockChanges(owner: HubEntityRef) {
    val index = LocalHubValues.current.index
    val source = index.field(owner,"substance") ?: return
    val changes = remember(index, source.key) {
        index.matches(source.key).filter { it.ref.moduleId == "substances" && it.ref.entityKind == "stock" }
    }
    if (changes.isEmpty()) return
    var show by remember(owner) { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text(stringResource(R.string.links_stock_changes)) }
    if (show) AlertDialog(
        onDismissRequest = { show = false },
        title = { Text(source.label) },
        text = {
            LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(changes, key = { it.ref.canonicalId }) { row ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.at?.let { Text(formatDateTime(it), style = MaterialTheme.typography.labelMedium) }
                        row.detail?.let { Text(it,style = MaterialTheme.typography.titleMedium) }
                        val fields = index.fields(row.ref)
                        HubValueLine(fields.filter { it.field == "stock.type" || it.field == "stock.unit" })
                        HubRecordTags(row.ref)
                        HubValueDetails(fields.filter { it.field.startsWith("calendar.") })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
private fun StockScreen(
    rows: List<StockUi>,
    query: String,
    onQueryChange: (String) -> Unit,
    onAdjust: (SubstanceEntity) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item { SearchBox(query = query, onQueryChange = onQueryChange) }
        items(rows, key = { it.substance.id }) { row ->
            ElevatedCard(
                modifier = Modifier.fillMaxWidth().combinedClickable(onClick = { onAdjust(row.substance) }, onLongClick = { onAdjust(row.substance) }),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SubstanceName(row.substance.id, row.substance.name, Modifier.weight(1f))
                        StockAmount(row.substance.id, row.substance.stockCurrent, row.substance.stockUnit)
                    }
                    val owner = substanceRef("substance", row.substance.id)
                    HubRecordTags(owner)
                    HubValueDetails(LocalHubValues.current.index.fields(owner)
                        .filter { it.field !in setOf("substance","stock.unit") && !it.personalTag })
                    StockChanges(owner)
                    Text(stringResource(R.string.daily_consumption, row.coverage.dailyConsumption.stockNumber(), row.substance.stockUnit))
                    Text(stringResource(R.string.covered_days, row.coverage.daysCovered?.let { "%.1f".format(Locale.US, it) } ?: stringResource(R.string.prn)))
                    Text(stringResource(R.string.exhaustion, row.coverage.exhaustionDate?.let { formatDateOnly(it) } ?: "-"))
                }
            }
        }
    }
}

private const val INTAKES_PAGE_SIZE = 50

@Composable
private fun SubstanceHistoryDialog(
    title: String,
    rows: List<HistoryUi>,
    onMore: (() -> Unit)?,
    onDismiss: () -> Unit,
    onEdit: (HistoryUi) -> Unit,
    onDelete: (HistoryUi) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manage_intakes_for, title)) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Keep a reader at the top on the newest intake, or anchor an older row by ID.
                itemsIndexed(rows, key = { index, row -> if (index == 0) "latest" else row.id }) { _, row ->
                    HistoryRow(row, { onEdit(row) }, { onDelete(row) })
                }
                if (onMore != null) item {
                    TextButton(onClick = onMore) { Text(stringResource(R.string.load_more_intakes)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } }
    )
}

@Composable
private fun HistoryRow(row: HistoryUi, onEdit: (() -> Unit)? = null, onDelete: (() -> Unit)? = null) {
    val color = if (row.ghost) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = color)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val owner = substanceRef("intake", row.id)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                com.gernalix.personalhub.core.ui.HubFieldFlow {
                    SubstanceName(row.substanceId, row.substanceName)
                    HubValueText(row.doseText, LocalHubValues.current.index.field(owner, "dose"), maxLines = 1, described = true)
                }
                Text(formatDateTime(row.timestampMs), style = MaterialTheme.typography.bodySmall)
                if (!row.ghost) {
                    HubRecordTags(owner)
                    HubRelatedFields(owner)
                }
            }
            Column {
                onEdit?.let { IconButton(onClick = it, modifier = Modifier.size(48.dp)) { Text("✎") } }
                onDelete?.let { IconButton(onClick = it, modifier = Modifier.size(48.dp).testTag("intake-delete-${row.id}")) { Text("🗑") } }
            }
        }
    }
}

@Composable
private fun PrescriptionScreen(
    substances: List<SubstanceEntity>,
    rows: List<PrescriptionUi>,
    onAdd: (SubstanceEntity) -> Unit,
    onEdit: (PrescriptionUi) -> Unit,
    onDelete: (PrescriptionUi) -> Unit,
) {
    var linkedPrescriptionId by remember { mutableStateOf<Long?>(null) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            SectionTitle(stringResource(R.string.new_prescription))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                substances.take(3).forEach { substance ->
                    FilterChip(selected = false, onClick = { onAdd(substance) }, label = { Text(substance.name, maxLines = 1) })
                }
            }
        }
        item { SectionTitle(stringResource(R.string.prescription_history)) }
        items(rows, key = { it.prescription.id }) { row ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val values = LocalHubValues.current
                        val ref = substanceRef("prescription", row.prescription.id)
                        SubstanceName(row.prescription.substanceId, row.substanceName)
                        HubLinkedParts(listOf("${row.prescription.remainingDoses}/" to null,
                            row.prescription.packageDoseCount.toString() to values.action(values.index.field(ref,"prescription.pack")),
                            " × " to null, "${row.prescription.doseMg.doseNumber()} mg" to values.action(values.index.field(ref, "dose"))))
                        HubValueText("${row.prescription.frequencyCount} / ${if (row.prescription.frequencyPeriod == "WEEK") "week" else "day"}",
                            values.index.field(ref,"prescription.frequency"), described = true)
                        HubValueText(formatDateOnly(LocalDate.ofEpochDay(row.prescription.prescriptionEpochDay)),
                            values.index.field(ref,"prescription.date"), described = true)
                        row.doctorName?.let { name ->
                            HubValueText(name, values.index.field(ref, "doctor")?.copy(label = name), described = true)
                        }
                        HubRecordTags(ref)
                        row.costAmount?.let { Text(it) }
                        HubRelatedFields(ref, except = setOf("prescription.pack","prescription.frequency","prescription.date"))
                    }
                    IconButton(onClick = { onEdit(row) }, modifier = Modifier.size(48.dp)) { Text("✎") }
                    IconButton(onClick = { onDelete(row) }, modifier = Modifier.size(48.dp)) { Text("🗑") }
                }
                TextButton(onClick = {
                    linkedPrescriptionId = if (linkedPrescriptionId == row.prescription.id) null else row.prescription.id
                }) { Text(stringResource(com.gernalix.personalhub.core.hubcontext.R.string.hub_context_links_title)) }
                if (linkedPrescriptionId == row.prescription.id) {
                    com.gernalix.personalhub.core.hubcontext.HubContextLinks(
                        com.gernalix.personalhub.contracts.database.HubEntityRef(
                            "substances", "prescription", row.prescription.id.toString(),
                        ),
                    )
                }
                }
            }
        }
    }
}

@Composable
private fun InteractionScreen(
    substances: List<SubstanceEntity>,
    states: List<DoseButtonState>,
    rules: List<InteractionRuleEntity>,
    onAddRule: (SubstanceEntity) -> Unit,
    onEditRule: (InteractionRuleEntity) -> Unit,
    onDeleteRule: (Long) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            SectionTitle(stringResource(R.string.rules))
            Text(stringResource(R.string.user_rules_only), style = MaterialTheme.typography.bodySmall)
        }
        items(rules, key = { "rule-${it.id}" }) { rule ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        SubstanceName(rule.sourceSubstanceId, substances.firstOrNull { it.id == rule.sourceSubstanceId }?.name.orEmpty())
                        val owner = substanceRef("interaction_rule",rule.id)
                        val fields = LocalHubValues.current.index.fields(owner)
                        val context = LocalContext.current
                        val intervals = remember(context, rule.avoidBeforeHours, rule.avoidAfterHours) {
                            listOfNotNull(
                                interactionInterval(context, rule.avoidBeforeHours, before = true),
                                interactionInterval(context, rule.avoidAfterHours, before = false),
                            )
                        }
                        HubValueLine(intervals)
                        HubRecordTags(owner)
                        HubValueDetails(fields.filter { it.field in setOf("target","interaction.mode","interaction.target") })
                    }
                    IconButton(onClick = { onEditRule(rule) }, modifier = Modifier.size(48.dp)) { Text("✎") }
                    IconButton(onClick = { onDeleteRule(rule.id) }, modifier = Modifier.size(48.dp)) { Text("🗑") }
                }
            }
        }
        items(substances, key = { "interaction-substance-${it.id}" }) { substance ->
            ElevatedCard(Modifier.fillMaxWidth().combinedClickable(onClick = { onAddRule(substance) }, onLongClick = { onAddRule(substance) })) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        SubstanceName(substance.id, substance.name)
                        Text(stringResource(R.string.add_interaction_rule))
                    }
                    Text("+", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        item { SectionTitle(stringResource(R.string.active_blocks)) }
        items(states.filter { it.block != null }, key = { "interaction-block-${it.substance.id}" }) { state ->
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SubstanceName(state.substance.id, state.substance.name)
                    val block = state.block
                    HubValueText(stringResource(R.string.blocked_by, block?.sourceName.orEmpty()),
                        block?.let { LocalHubValues.current.index.field(substanceRef("substance", it.sourceSubstanceId), "substance") })
                    Text(stringResource(R.string.countdown, SostanzeEngine.countdownText(state.block?.remainingMs ?: 0)))
                }
            }
        }
    }
}

@Composable
private fun SearchBox(query: String, onQueryChange: (String) -> Unit) {
    com.gernalix.personalhub.core.ui.HubSearchField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        label = stringResource(R.string.search),
    )
}

@Composable
private fun SectionTitle(title: String, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        trailing?.invoke()
    }
}

@Composable
private fun SubstanceDialog(
    initial: SubstanceEntity,
    initialTags: List<HubTagEntity>,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (
        substance: SubstanceEntity,
        tags: SubstanceTagEdit?,
        preserveCurrentStock: Boolean,
        createSinceWhen: Boolean,
        selectedSourceId: String?,
        onResult: (SubstanceSaveOutcome) -> Unit,
    ) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial.name) }
    var type by remember(initial) { mutableStateOf(initial.type) }
    val originalStockText = initial.stockCurrent.stockNumber()
    var stock by remember(initial) { mutableStateOf(originalStockText) }
    val stockTarget = stock.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val preserveCurrentStock = initial.id != 0L && stockTarget == originalStockText.toDoubleOrNull()
    val originalDoseText = initial.dosePerIntake.doseNumber()
    var dose by remember(initial) { mutableStateOf(originalDoseText) }
    val doseTarget = (if (dose == originalDoseText) initial.dosePerIntake else dose.toDoubleOrNull())
        ?.takeIf { it.isFinite() && it > 0.0 }
    var frequency by remember(initial) { mutableStateOf(initial.dailyFrequency.toString()) }
    var prn by remember(initial) { mutableStateOf(initial.prn) }
    var forever by remember(initial) { mutableStateOf(initial.forever) }
    var editedTags by remember(initial) { mutableStateOf<String?>(null) }
    var tagsAtFirstEdit by remember(initial) { mutableStateOf<List<HubTagEntity>?>(null) }
    val addedAt = remember(initial.id) { System.currentTimeMillis() }
    var createSinceWhen by remember(initial.id) { mutableStateOf(false) }
    var saving by remember(initial.id) { mutableStateOf(false) }
    var saveError by remember(initial) { mutableStateOf<Int?>(null) }
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("substance-editor").semantics { if (initial.id != 0L) contentDescription = "hub-detail-substances/substance/${initial.id}" },
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(if (initial.id == 0L) stringResource(R.string.new_substance) else stringResource(R.string.edit_substance))
                saveError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (initial.id != 0L) {
                    com.gernalix.personalhub.core.hubcontext.HubContextLinks(
                        com.gernalix.personalhub.contracts.database.HubEntityRef("substances", "substance", initial.id.toString()),
                    )
                }
                OutlinedTextField(name, { name = it; saveError = null }, label = { Text(stringResource(R.string.name)) }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = type == SubstanceTypes.FARMACO, enabled = !saving, onClick = { type = SubstanceTypes.FARMACO }, label = { Text(stringResource(R.string.drug)) })
                    FilterChip(selected = type == SubstanceTypes.INTEGRATORE, enabled = !saving, onClick = { type = SubstanceTypes.INTEGRATORE }, label = { Text(stringResource(R.string.supplement)) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        stock,
                        { stock = it.numberText() },
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.stock_amount, initial.stockUnit)) },
                        enabled = !saving,
                        isError = stockTarget == null,
                        singleLine = true,
                    )
                    OutlinedTextField(initial.stockUnit, {}, modifier = Modifier.weight(1f), label = { Text(stringResource(R.string.unit)) }, singleLine = true, enabled = false)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(dose, { dose = it.numberText() }, modifier = Modifier.weight(1f), label = { Text(stringResource(R.string.dose_amount, initial.doseUnit)) }, enabled = !saving, isError = doseTarget == null, singleLine = true)
                    OutlinedTextField(initial.doseUnit, {}, modifier = Modifier.weight(1f), label = { Text(stringResource(R.string.dose_unit)) }, singleLine = true, enabled = false)
                }
                OutlinedTextField(frequency, { frequency = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.daily_frequency)) }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = editedTags ?: initialTags.joinToString(", ") { it.name },
                    onValueChange = {
                        if (tagsAtFirstEdit == null) tagsAtFirstEdit = initialTags
                        editedTags = it
                        saveError = null
                    },
                    label = { Text(stringResource(R.string.context_tags)) },
                    enabled = !saving,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.as_needed))
                    Switch(prn, { prn = it }, enabled = !saving)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.forever))
                    Switch(forever, { forever = it }, enabled = !saving)
                }
                if (initial.id == 0L) {
                    SinceWhenCreationControl(
                        timestampSources = listOf(SinceWhenTimestampSource(
                            "added_at",
                            stringResource(R.string.since_when_added_to_ph),
                            addedAt,
                            true,
                        )),
                        enabled = createSinceWhen,
                        selectedSourceId = "added_at",
                        saving = saving,
                        onEnabledChange = { createSinceWhen = it },
                        onSourceSelected = {},
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = name.trim().isNotBlank() && stockTarget != null && doseTarget != null && !saving, onClick = {
                if (saving) return@Button
                saving = true
                saveError = null
                val tagEdit = tagsAtFirstEdit?.let { baseline ->
                    editedTags?.takeIf { it != baseline.joinToString(", ") { tag -> tag.name } }
                        ?.let { SubstanceTagEdit(baseline.associate { tag -> tag.id to tag.name }, it.split(',')) }
                }
                onSave(
                    initial.copy(
                        name = name.trim(),
                        type = type,
                        stockCurrent = requireNotNull(stockTarget),
                        dosePerIntake = requireNotNull(doseTarget),
                        dailyFrequency = if (prn) 0 else frequency.toIntOrNull()?.coerceAtLeast(0) ?: 1,
                        prn = prn,
                        forever = forever,
                    ),
                    tagEdit,
                    preserveCurrentStock,
                    createSinceWhen,
                    "added_at",
                    { outcome ->
                        saving = false
                        saveError = when (outcome) {
                            is SubstanceSaveOutcome.Saved -> null
                            is SubstanceSaveOutcome.Duplicate, is SubstanceSaveOutcome.Invalid -> R.string.duplicate_name
                            is SubstanceSaveOutcome.RestoreRequired -> R.string.restore_existing_name
                            SubstanceSaveOutcome.Changed -> R.string.substance_save_changed
                            SubstanceSaveOutcome.Missing -> R.string.substance_save_missing
                            SubstanceSaveOutcome.StorageFailed -> R.string.substance_save_failed
                        }
                    },
                )
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete, enabled = !saving) { Text(stringResource(R.string.delete)) }
                }
                TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
            }
        }
    )
}

@Composable
private fun StockAdjustDialog(
    substance: SubstanceEntity,
    onDismiss: () -> Unit,
    onSave: (Double, String?, (StockOutcome) -> Unit) -> Unit,
) {
    var sign by remember(substance.id) { mutableDoubleStateOf(-1.0) }
    var amount by remember(substance.id) { mutableStateOf("") }
    var note by remember(substance.id) { mutableStateOf("") }
    var available by remember(substance.id) { mutableDoubleStateOf(substance.stockCurrent) }
    var saving by remember(substance.id) { mutableStateOf(false) }
    var failure by remember(substance.id) { mutableStateOf<StockOutcome?>(null) }
    val quantity = amount.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val invalidAmount = amount.isNotBlank() && quantity == null
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("stock-adjust-editor"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.edit_stock_for, substance.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.current_stock, available.stockNumber(), substance.stockUnit))
                val message = when (failure) {
                    is StockOutcome.Insufficient -> stringResource(R.string.stock_adjust_insufficient, available.stockNumber(), substance.stockUnit)
                    StockOutcome.NotFound -> stringResource(R.string.substance_save_missing)
                    StockOutcome.UnitChanged -> stringResource(R.string.stock_adjust_unit_changed)
                    StockOutcome.Invalid -> stringResource(R.string.stock_adjust_invalid)
                    StockOutcome.StorageFailed -> stringResource(R.string.stock_adjust_failed)
                    else -> null
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = sign > 0, enabled = !saving, onClick = { sign = 1.0; failure = null }, label = { Text(stringResource(R.string.refill_plus)) })
                    FilterChip(selected = sign < 0, enabled = !saving, onClick = { sign = -1.0; failure = null }, label = { Text(stringResource(R.string.consumption_minus)) })
                }
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.numberText(); failure = null },
                    label = { Text(stringResource(R.string.stock_change_amount, substance.stockUnit)) },
                    supportingText = if (invalidAmount) {
                        { Text(stringResource(R.string.stock_adjust_invalid)) }
                    } else null,
                    enabled = !saving,
                    isError = invalidAmount,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("stock-adjust-amount"),
                )
                OutlinedTextField(note, { note = it }, enabled = !saving,
                    label = { Text(stringResource(R.string.optional_note)) }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(enabled = !saving && quantity != null, onClick = {
                if (saving || quantity == null) return@Button
                saving = true
                failure = null
                onSave(sign * quantity, note) { outcome ->
                    saving = false
                    when (outcome) {
                        is StockOutcome.Applied, StockOutcome.NoChange -> onDismiss()
                        is StockOutcome.Insufficient -> {
                            available = outcome.available
                            failure = outcome
                        }
                        else -> failure = outcome
                    }
                }
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

private class PrescriptionPrefillRequest(val name: String)

@Composable
private fun <T> prescriptionChoices(
    owner: Any,
    query: String,
    minimumLength: Int,
    search: suspend (String) -> List<T>,
): List<T> {
    val needle = query.trim()
    val result = remember(owner, needle) { mutableStateOf(emptyList<T>()) }
    LaunchedEffect(result) {
        if (needle.length >= minimumLength) {
            val choices = search(needle)
            ensureActive()
            result.value = choices
        }
    }
    return result.value
}

@Composable
internal fun PrescriptionCreateDialog(
    initialName: String,
    suggestions: List<String>,
    loadPreviousPrescription: suspend (String) -> PrescriptionEntity?,
    searchDoctors: suspend (String) -> List<DoctorChoice>,
    searchCosts: suspend (String) -> List<CostChoice>,
    onDismiss: () -> Unit,
    onSave: (PrescriptionDraft, (Boolean) -> Unit) -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    var packages by remember { mutableStateOf("") }
    var dose by remember { mutableStateOf("") }
    var prefilledDose by remember { mutableStateOf<Double?>(null) }
    var frequency by remember { mutableStateOf("1") }
    var weekly by remember { mutableStateOf(false) }
    var doctorQuery by remember { mutableStateOf("") }
    var doctorId by remember { mutableStateOf<Long?>(null) }
    var costId by remember { mutableStateOf<Long?>(null) }
    var prefillRequest by remember(initialName) { mutableStateOf<PrescriptionPrefillRequest?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val doctorChoices = prescriptionChoices(initialName, doctorQuery, 2, searchDoctors)
    val costChoices = prescriptionChoices(initialName, name, 1, searchCosts)
    val today = LocalDate.now().toEpochDay()
    var orderEpochDay by rememberSaveable { mutableLongStateOf(today) }
    var prescriptionEpochDay by rememberSaveable { mutableLongStateOf(today) }
    fun changeName(value: String) {
        prefillRequest = null
        if (!name.trim().equals(value.trim(), ignoreCase = true)) costId = null
        name = value
    }

    LaunchedEffect(prefillRequest) {
        val request = prefillRequest ?: return@LaunchedEffect
        val previous = loadPreviousPrescription(request.name)
        ensureActive()
        if (prefillRequest !== request) return@LaunchedEffect
        prefillRequest = null
        if (previous == null) return@LaunchedEffect
        packages = previous.packageDoseCount.toString()
        prefilledDose = previous.doseMg
        dose = previous.doseMg.clean()
        frequency = previous.frequencyCount.toString()
        weekly = previous.frequencyPeriod == "WEEK"
        doctorId = previous.doctorContactId
        costId = previous.financeTransactionId
    }
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(stringResource(R.string.new_prescription))
                if (saveFailed) Text(stringResource(R.string.prescription_save_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, ::changeName, label = { Text(stringResource(R.string.name)) }, modifier = Modifier.fillMaxWidth().testTag("prescription-create-name"))
                suggestions.filter { it.contains(name, true) && !it.equals(name, true) }.take(4).forEach { suggestion ->
                    TextButton(onClick = {
                        changeName(suggestion)
                        prefillRequest = PrescriptionPrefillRequest(suggestion)
                    }) { Text(suggestion) }
                }
                OutlinedTextField(packages, { prefillRequest = null; packages = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.prescription_package_intakes)) }, modifier = Modifier.fillMaxWidth().testTag("prescription-create-packages"))
                OutlinedTextField(dose, { prefillRequest = null; dose = it.numberText() }, label = { Text(stringResource(R.string.dose_mg)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(frequency, { prefillRequest = null; frequency = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.prescription_intake_frequency)) }, modifier = Modifier.fillMaxWidth())
                PrescriptionFrequencyChoice(weekly) { prefillRequest = null; weekly = it }
                Text(stringResource(R.string.prescription_intake_explanation), style = MaterialTheme.typography.bodySmall)
                EpochDayPickerField(
                    label = stringResource(R.string.order_date),
                    epochDay = orderEpochDay,
                    onEpochDayChange = { orderEpochDay = it },
                )
                EpochDayPickerField(
                    label = stringResource(R.string.prescription_date),
                    epochDay = prescriptionEpochDay,
                    onEpochDayChange = { prescriptionEpochDay = it },
                )
                val projected = SostanzeEngine.depletionDate(packages.toIntOrNull() ?: -1, frequency.toIntOrNull() ?: 0, if (weekly) "WEEK" else "DAY", LocalDate.now())
                Text("Estimated depletion: ${projected?.let(::formatDateOnly) ?: "-"}")
                OutlinedTextField(doctorQuery, { prefillRequest = null; doctorQuery = it; doctorId = null }, label = { Text("Doctor") }, modifier = Modifier.fillMaxWidth().testTag("prescription-create-doctor-search"))
                doctorChoices.take(5).forEach { choice ->
                    FilterChip(selected = doctorId == choice.id, onClick = { prefillRequest = null; doctorId = choice.id; doctorQuery = choice.name }, label = { Text(choice.name) })
                }
                if (costChoices.isEmpty()) Text("No matching Finance entries")
                costChoices.take(5).forEach { choice ->
                    FilterChip(
                        selected = costId == choice.id,
                        onClick = { prefillRequest = null; costId = choice.id },
                        label = { Column { Text(choice.title); Text(com.gernalix.personalhub.contracts.database.HubTimestamp.format(choice.occurredAt), style = MaterialTheme.typography.labelSmall) } },
                    )
                }
            }
        },
        confirmButton = {
            val packageCount = packages.toIntOrNull()
            val mg = prefilledDose?.takeIf { dose == it.clean() } ?: dose.toDoubleOrNull()
            val count = frequency.toIntOrNull()
            Button(enabled = !saving && name.isNotBlank() && packageCount != null && packageCount > 0 && mg != null && mg.isFinite() && mg > 0 && count != null && count > 0, onClick = {
                if (saving) return@Button
                prefillRequest = null
                saving = true
                saveFailed = false
                val draft = PrescriptionDraft(name.trim(), packageCount!!, packageCount, mg!!, if (weekly) "WEEK" else "DAY", count!!, orderEpochDay, prescriptionEpochDay, doctorId, costId)
                onSave(draft) { saved ->
                    saving = false
                    if (saved) onDismiss() else saveFailed = true
                }
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
private fun PrescriptionFrequencyChoice(weekly: Boolean, onChange: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !weekly, onClick = { onChange(false) }, label = { Text(stringResource(R.string.prescription_per_day)) })
        FilterChip(selected = weekly, onClick = { onChange(true) }, label = { Text(stringResource(R.string.prescription_per_week)) })
    }
}

@Composable
internal fun PrescriptionEditDialog(
    row: PrescriptionUi,
    searchDoctors: suspend (String) -> List<DoctorChoice>,
    searchCosts: suspend (String) -> List<CostChoice>,
    onDismiss: () -> Unit,
    onSave: (PrescriptionEntity, PrescriptionEntity, (PrescriptionEditOutcome) -> Unit) -> Unit,
) {
    val initial = row.prescription
    var packages by remember(initial.id) { mutableStateOf(initial.packageDoseCount.toString()) }
    var remaining by remember(initial.id) { mutableStateOf(initial.remainingDoses.toString()) }
    val originalDoseText = remember(initial.id) { initial.doseMg.clean() }
    var dose by remember(initial.id) { mutableStateOf(originalDoseText) }
    var frequency by remember(initial.id) { mutableStateOf(initial.frequencyCount.toString()) }
    var weekly by remember(initial.id) { mutableStateOf(initial.frequencyPeriod == "WEEK") }
    var orderEpochDay by rememberSaveable(initial.id) { mutableLongStateOf(initial.orderEpochDay) }
    var prescriptionEpochDay by rememberSaveable(initial.id) { mutableLongStateOf(initial.prescriptionEpochDay) }
    var doctorId by remember(initial.id) { mutableStateOf(initial.doctorContactId) }
    var costId by remember(initial.id) { mutableStateOf(initial.financeTransactionId) }
    var doctorLabel by remember(initial.id) { mutableStateOf(row.doctorName) }
    var costLabel by remember(initial.id) { mutableStateOf(row.costAmount) }
    var doctorQuery by remember(initial.id) { mutableStateOf("") }
    var costQuery by remember(initial.id) { mutableStateOf(row.substanceName) }
    var saving by remember(initial.id) { mutableStateOf(false) }
    var error by remember(initial.id) { mutableStateOf<Int?>(null) }
    val doctorChoices = prescriptionChoices(initial.id, doctorQuery, 2, searchDoctors)
    val costChoices = prescriptionChoices(initial.id, costQuery, 1, searchCosts)
    val depletion = SostanzeEngine.depletionDate(
        remaining.toIntOrNull() ?: -1,
        frequency.toIntOrNull() ?: 0,
        if (weekly) "WEEK" else "DAY",
        LocalDate.now(),
    )
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        modifier = Modifier.testTag("prescription-editor"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(row.substanceName)
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(packages, { packages = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.prescription_package_intakes)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(remaining, { remaining = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.prescription_remaining_intakes)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(dose, { dose = it.numberText() }, label = { Text(stringResource(R.string.dose_mg)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(frequency, { frequency = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.prescription_intake_frequency)) }, modifier = Modifier.fillMaxWidth())
                PrescriptionFrequencyChoice(weekly) { weekly = it }
                Text(stringResource(R.string.prescription_intake_explanation), style = MaterialTheme.typography.bodySmall)
                EpochDayPickerField(
                    label = stringResource(R.string.order_date),
                    epochDay = orderEpochDay,
                    onEpochDayChange = { orderEpochDay = it },
                )
                EpochDayPickerField(
                    label = stringResource(R.string.prescription_date),
                    epochDay = prescriptionEpochDay,
                    onEpochDayChange = { prescriptionEpochDay = it },
                )
                Text("Estimated depletion: ${depletion?.let(::formatDateOnly) ?: "-"}")
                Text(stringResource(R.string.prescription_doctor))
                if (doctorId != null) {
                    Text(doctorLabel ?: stringResource(R.string.prescription_link_unavailable))
                    TextButton(modifier = Modifier.testTag("prescription-remove-doctor"), onClick = { doctorId = null; doctorLabel = null }) {
                        Text(stringResource(R.string.prescription_remove_doctor))
                    }
                }
                OutlinedTextField(doctorQuery, { doctorQuery = it }, label = { Text(stringResource(R.string.prescription_search_doctor)) }, modifier = Modifier.fillMaxWidth().testTag("prescription-doctor-search"))
                doctorChoices.take(5).forEach { choice ->
                    FilterChip(selected = doctorId == choice.id, onClick = { doctorId = choice.id; doctorLabel = choice.name }, label = { Text(choice.name) })
                }
                Text(stringResource(R.string.prescription_cost))
                if (costId != null) {
                    Text(costLabel ?: stringResource(R.string.prescription_link_unavailable))
                    TextButton(modifier = Modifier.testTag("prescription-remove-cost"), onClick = { costId = null; costLabel = null }) {
                        Text(stringResource(R.string.prescription_remove_cost))
                    }
                }
                OutlinedTextField(costQuery, { costQuery = it }, label = { Text(stringResource(R.string.prescription_search_cost)) }, modifier = Modifier.fillMaxWidth().testTag("prescription-cost-search"))
                costChoices.take(5).forEach { choice ->
                    FilterChip(selected = costId == choice.id, onClick = {
                        costId = choice.id
                        costLabel = "${choice.title} · ${choice.amount} · ${com.gernalix.personalhub.contracts.database.HubTimestamp.format(choice.occurredAt)}"
                    }, label = { Column {
                        Text(choice.title)
                        Text("${choice.amount} · ${com.gernalix.personalhub.contracts.database.HubTimestamp.format(choice.occurredAt)}", style = MaterialTheme.typography.labelSmall)
                    } })
                }
            }
        },
        confirmButton = {
            val packageCount = packages.toIntOrNull()
            val left = remaining.toIntOrNull()
            val mg = if (dose == originalDoseText) initial.doseMg else dose.toDoubleOrNull()
            val count = frequency.toIntOrNull()
            Button(enabled = !saving && packageCount != null && packageCount > 0 && left != null && left in 0..packageCount && mg != null && mg.isFinite() && mg > 0 && count != null && count > 0,
                onClick = {
                    if (saving) return@Button
                    saving = true
                    error = null
                    val edited = initial.copy(
                        packageDoseCount = packageCount!!, remainingDoses = left!!, doseMg = mg!!,
                        frequencyCount = count!!, frequencyPeriod = if (weekly) "WEEK" else "DAY",
                        orderEpochDay = orderEpochDay,
                        prescriptionEpochDay = prescriptionEpochDay,
                        doctorContactId = doctorId, financeTransactionId = costId,
                    )
                    onSave(initial, edited) { outcome ->
                        saving = false
                        when (outcome) {
                            PrescriptionEditOutcome.Saved -> onDismiss()
                            PrescriptionEditOutcome.Changed -> error = R.string.prescription_save_changed
                            PrescriptionEditOutcome.Missing -> error = R.string.prescription_save_missing
                            PrescriptionEditOutcome.Invalid -> error = R.string.prescription_save_invalid
                            PrescriptionEditOutcome.StorageFailed -> error = R.string.prescription_save_failed
                        }
                    }
                }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun IntakeEditDialog(row: HistoryUi, onDismiss: () -> Unit,
    onSave: (Long?, Double, (IntakeEditOutcome) -> Unit) -> Unit) {
    val originalTime = remember(row.id) { com.gernalix.personalhub.core.hubcontext.formatHubDateTimeInput(row.timestampMs) }
    var timestamp by remember(row.id) { mutableStateOf(originalTime) }
    val originalDose = remember(row.intake) { row.intake.totalDose }
    var dose by remember(row.intake) { mutableStateOf(originalDose.doseNumber()) }
    var saving by remember(row.id) { mutableStateOf(false) }
    var error by remember(row.id) { mutableStateOf<Int?>(null) }
    val timeChanged = timestamp != originalTime
    val editedTime = if (timeChanged) runCatching {
        com.gernalix.personalhub.core.hubcontext.parseHubDateTime(timestamp)
    }.getOrNull() else null
    val timeIsValid = !timeChanged || editedTime != null
    val parsedDose = dose.positiveDose()
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Column {
                Text(stringResource(R.string.edit))
                error?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        text = { Column(Modifier.testTag("intake-editor").verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(row.substanceName)
            OutlinedTextField(timestamp, { timestamp = it; error = null }, label = { Text(stringResource(R.string.intake_edit_time)) },
                isError = !timeIsValid, enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("intake-editor-time"))
            IntakeDoseField(dose, row.intake.doseUnit, saving, "intake-editor-dose") {
                dose = it
                error = null
            }
        } },
        confirmButton = { Button(enabled = !saving && timeIsValid && parsedDose != null, onClick = {
            saving = true
            error = null
            onSave(editedTime, requireNotNull(parsedDose)) { result ->
                saving = false
                when (result) {
                    IntakeEditOutcome.Updated -> onDismiss()
                    IntakeEditOutcome.NotFound -> error = R.string.intake_edit_missing
                    IntakeEditOutcome.UnsupportedUnits -> error = R.string.intake_edit_units
                    IntakeEditOutcome.Invalid -> error = R.string.intake_edit_invalid
                    IntakeEditOutcome.StorageFailed -> error = R.string.intake_edit_save_failed
                    IntakeEditOutcome.Changed -> error = R.string.intake_edit_changed
                }
            }
        }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun InteractionRuleDialog(source: SubstanceEntity, initial: InteractionRuleEntity?, onDismiss: () -> Unit, onSave: (Double, Double) -> Unit) {
    var before by remember(initial?.id) { mutableStateOf(initial?.avoidBeforeHours?.clean() ?: "2") }
    var after by remember(initial?.id) { mutableStateOf(initial?.avoidAfterHours?.clean() ?: "2") }
    com.gernalix.personalhub.core.ui.HubEditorDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.interaction_for, source.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.target_all_future))
                OutlinedTextField(before, { before = it.numberText() }, label = { Text(stringResource(R.string.avoid_before_hours)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(after, { after = it.numberText() }, label = { Text(stringResource(R.string.avoid_after_hours)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(onClick = { onSave(before.toDoubleOrNull() ?: 0.0, after.toDoubleOrNull() ?: 0.0) }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable

private fun ConfirmDeleteDialog(name: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_substance_title)) },
        text = { Text(stringResource(R.string.delete_substance_message, name)) },
        confirmButton = { Button(onClick = onConfirm) { Text(stringResource(R.string.archive)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

private fun formatTime(ms: Long): String =
    HubTimeFormat.pattern(ms, "HH:mm")

private fun formatDateTime(ms: Long): String {
    val local = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    val pattern = if (local.toLocalDate() == today) "HH:mm" else "d/M/yy - HH:mm"
    return HubTimeFormat.pattern(ms, pattern)
}

private fun formatDateOnly(date: LocalDate): String =
    HubTimeFormat.localDate(date, "d/M/yy")

// Keep fractional stock readable without displaying binary subtraction artefacts.
private fun Double.stockNumber(): String =
    if (isFinite()) toBigDecimal().round(java.math.MathContext(15)).stripTrailingZeros().toPlainString() else "—"

private fun Double.clean(): String =
    if (this % 1.0 == 0.0) toLong().toString() else "%.2f".format(Locale.US, this).trimEnd('0').trimEnd('.')

private fun String.numberText(): String =
    filter { it.isDigit() || it == '.' || it == ',' }.replace(',', '.')
