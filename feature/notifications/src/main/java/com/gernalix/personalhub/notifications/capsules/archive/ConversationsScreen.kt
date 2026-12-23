package com.gernalix.personalhub.notifications.capsules.archive

import com.gernalix.personalhub.core.hubcontext.*
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldRole
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.notifications.R
import com.gernalix.personalhub.core.ui.HubTimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.time.Instant
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable internal fun ConversationsScreen(onBack: () -> Unit) {
    val context=LocalContext.current
    val archive=remember { ArchiveStore.get(context) }; val store=remember { ConversationsStore(archive) }
    val people=remember { PeopleBridge(context) }; val profile=people.profile
    val normalized by ArchiveStore.conversationChanges.collectAsState()
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableStateOf<ConversationRow?>(null) }
    var person by remember { mutableStateOf<PersonChoice?>(null) }
    var search by remember { mutableStateOf("") };var app by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") };var until by remember { mutableStateOf("") }
    var normalizationFailed by remember { mutableStateOf(false) }
    var appLoadFailed by remember { mutableStateOf(false) }
    var actionFailed by remember { mutableStateOf(false) }
    var pickPerson by remember { mutableStateOf(false) }
    var mapping by remember { mutableStateOf<Pair<String,String>?>(null) }
    var sources by remember { mutableStateOf<List<ArchiveEvent>?>(null) }
    var senderChoices by remember { mutableStateOf<List<IdentityRow>?>(null) }
    val conversationPages = remember(app) { ArchivePageState<ConversationRow, ConversationRow>() }
    val messagePages = remember(selected?.id, person?.id, profile, search, app, from, until) { ArchivePageState<MessageRow, MessageRow>() }
    val showingConversations = selected == null && person == null && search.isBlank() && from.isBlank() && until.isBlank()
    val visiblePages = if (showingConversations) conversationPages else messagePages
    LaunchedEffect(archive) {
        ArchiveStore.changes.collect {
            trackArchiveOperation({ normalizationFailed = it }) {
                archive.drainPendingNormalization()
            }
        }
    }
    LaunchedEffect(store) {
        ArchiveStore.conversationChanges.collect {
            trackArchiveOperation({ appLoadFailed = it }) {
                apps = withContext(Dispatchers.IO) { store.apps() }
            }
        }
    }
    val sourceApp = app
    if (showingConversations) {
        LoadArchivePages(conversationPages, normalized, ConversationRow::id) { after ->
            store.conversationPage(after, sourceApp)
        }
    } else {
        val conversationId = selected?.id.orEmpty()
        val personId = person?.id.orEmpty()
        val query = search
        val fromText = from
        val untilText = until
        LoadArchivePages(messagePages, normalized, MessageRow::id) { before ->
            val (start, end) = archiveDateBounds(fromText, untilText)
            store.messagePage(conversationId, personId, profile, sourceApp, query, start, end, before)
        }
    }
    val links = remember(conversationPages.rows, messagePages.rows, selected) {
        buildSet {
            (conversationPages.rows + listOfNotNull(selected)).forEach { c ->
                add(ArchiveLink(c.app, app = c.app))
                addAll(c.properties(context))
                add(ArchiveLink(c.title, thread = c.id))
            }
            messagePages.rows.forEach { m ->
                add(ArchiveLink(m.app, app = m.app))
                addAll(m.properties(context))
                add(ArchiveLink(m.title, thread = m.conversation))
                if (m.sender.isNotBlank()) add(ArchiveLink(m.sender, sender = m.identity))
            }
        }
    }
    val action = archiveActions(archive, normalized, links)
    var mapped by remember(profile) { mutableStateOf(emptyMap<Pair<String, String>, List<HubValue>>()) }
    LaunchedEffect(profile, normalized) {
        trackArchiveOperation({ if (it) actionFailed = true }) {
            mapped = withContext(Dispatchers.IO) { archive.mappedPeople(context, profile) }
        }
    }
    val peopleValues = mapped
    val phrases = remember(archive, normalized) { ArchivePhraseLookup(archive) }
    val selectPhrase = rememberPhraseAction(archive, normalized)
    val owners = remember(conversationPages.rows, messagePages.rows) {
        conversationPages.rows.map { HubEntityRef("notifications", "conversation", it.id) } +
            messagePages.rows.map { HubEntityRef("notifications", "message", it.id.toString()) }
    }
    HubValueHost(revision = peopleValues to owners, load = {
        owners.forEach(::request)
        peopleValues.values.flatten().forEach { it.ref?.let(::request) }
    }) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Row { TextButton(onClick=onBack){Text(stringResource(R.string.back))};Text(stringResource(R.string.conversations_title),style=MaterialTheme.typography.titleLarge) }
        Text(stringResource(R.string.conversations_limits),style=MaterialTheme.typography.bodySmall)
        if (normalizationFailed || appLoadFailed || visiblePages.failed || actionFailed) {
            Text(stringResource(R.string.archive_error))
        }
        com.gernalix.personalhub.core.ui.HubSearchField(search,{search=it},label=stringResource(R.string.search),singleLine=false,modifier=Modifier.fillMaxWidth())
        var appMenu by remember { mutableStateOf(false) }
        Row {
            Box { TextButton(onClick={appMenu=true}){Text(if(app.isBlank())stringResource(R.string.all_apps)else app)}
                DropdownMenu(appMenu,{appMenu=false}) {
                    DropdownMenuItem(text={Text(stringResource(R.string.all_apps))},onClick={app="";selected=null;appMenu=false})
                    apps.forEach { value->DropdownMenuItem(text={Text(value)},onClick={app=value;selected=null;appMenu=false}) }
                }
            }
            TextButton(onClick={pickPerson=true}){Text(person?.label ?: stringResource(R.string.all_people))}
            if(person!=null)TextButton(onClick={person=null;selected=null}){Text(stringResource(R.string.clear))}
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(from,{from=it},label={Text(stringResource(R.string.date_from))},modifier=Modifier.weight(1f),singleLine=true)
            OutlinedTextField(until,{until=it},label={Text(stringResource(R.string.date_until))},modifier=Modifier.weight(1f),singleLine=true)
        }
        selected?.let { c ->
            HubRoleLink(HubFieldRole.Conversation, c.title, action(ArchiveLink(c.title, thread = c.id)))
            FlowRow {
                TextButton(onClick={selected=null}){Text(stringResource(R.string.all_conversations))}
                TextButton(onClick={mapping="conversation" to c.id}){Text(stringResource(R.string.link_conversation))}
                TextButton(onClick = {
                    scope.launch {
                        trackArchiveOperation({ actionFailed = it }) {
                            senderChoices = withContext(Dispatchers.IO) { store.identities(c.id) }
                        }
                    }
                }) { Text(stringResource(R.string.link_identity)) }
            }
        }
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(showingConversations) {
                items(conversationPages.rows,key={it.id}) { c -> Card(Modifier.fillMaxWidth().clickable { selected=c }) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val thread = action(ArchiveLink(c.title, thread = c.id))
                    HubRoleLink(HubFieldRole.Conversation, c.title, thread, style = MaterialTheme.typography.titleMedium)
                    HubFieldFlow {
                        HubRoleLink(HubFieldRole.Application, c.app, action(ArchiveLink(c.app, app = c.app)))
                        c.properties(context).forEach { link -> HubRoleLink(link.field?.role, link.label, action(link)) }
                    }
                    peopleValues["conversation" to c.id]?.let { HubValueLine(it) }
                    HubRecordTags(HubEntityRef("notifications", "conversation", c.id))
                    TextButton(onClick={mapping="conversation" to c.id}){Text(stringResource(R.string.link_conversation))}
                } } }
            } else {
                items(messagePages.rows,key={it.id}) { m -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val thread = action(ArchiveLink(m.title, thread = m.conversation))
                    val sender = action(ArchiveLink(m.sender, sender = m.identity))
                    HubRoleLink(HubFieldRole.Sender, m.sender.ifBlank { stringResource(R.string.unknown_sender) }, sender,
                        style = MaterialTheme.typography.titleMedium)
                    HubFieldFlow {
                        HubRoleLink(HubFieldRole.Application, m.app, action(ArchiveLink(m.app, app = m.app)))
                        if (m.title.isNotBlank()) HubRoleLink(HubFieldRole.Conversation, m.title, thread)
                    }
                    val contacts = (peopleValues["identity" to m.identity].orEmpty() +
                        peopleValues["conversation" to m.conversation].orEmpty()).distinctBy { it.key }
                    if (contacts.isNotEmpty()) HubValueLine(contacts)
                    if (m.text.isBlank()) Text(stringResource(R.string.attachment_only))
                    else ArchiveText(m.text, phrases, selectPhrase)
                    HubRecordTags(HubEntityRef("notifications", "message", m.id.toString()))
                    Text(HubTimeFormat.dateTime(Instant.parse(m.time).toEpochMilli()))
                    HubFieldFlow {
                        m.properties(context).forEach { link ->
                            HubRoleLink(link.field?.role,link.label,action(link),MaterialTheme.typography.bodySmall)
                        }
                    }
                    if(m.revisionOf!=null)Text(stringResource(R.string.possible_revision))
                    Row {
                        TextButton(onClick = {
                            scope.launch {
                                trackArchiveOperation({ actionFailed = it }) {
                                    sources = withContext(Dispatchers.IO) {
                                        store.sources(m.id).mapNotNull { archive.event(it.event) }
                                    }
                                }
                            }
                        }) { Text(stringResource(R.string.provenance)) }
                        if (selected == null) TextButton(onClick = {
                            scope.launch {
                                trackArchiveOperation({ actionFailed = it }) {
                                    selected = withContext(Dispatchers.IO) { store.conversation(m.conversation) }
                                }
                            }
                        }) { Text(stringResource(R.string.open_thread)) }
                        TextButton(onClick={mapping="identity" to m.identity}){Text(stringResource(R.string.link_identity))}
                    }
                } } }
            }
            item {
                if (visiblePages.failed) {
                    TextButton(onClick = visiblePages::retry, enabled = !visiblePages.loading) { Text(stringResource(R.string.retry)) }
                } else if (visiblePages.hasMore) {
                    TextButton(onClick = visiblePages::requestMore, enabled = !visiblePages.loading) { Text(stringResource(R.string.more)) }
                } else if (!showingConversations && !visiblePages.loading && messagePages.rows.isEmpty()) {
                    Text(stringResource(R.string.no_messages))
                }
            }
        }
    }
    }
    if(pickPerson) PeoplePicker(people, emptyList(),onDismiss={pickPerson=false}) { choice -> person=choice;selected=null;pickPerson=false }
    mapping?.let { target ->
        MappingDialog(people, store, profile, target, onDismiss = { mapping = null }, onFailureChanged = { actionFailed = it })
    }
    senderChoices?.let { choices -> AlertDialog(onDismissRequest={senderChoices=null},title={Text(stringResource(R.string.link_identity))},text={LazyColumn { items(choices,key={it.id}) { row -> TextButton(onClick={mapping="identity" to row.id;senderChoices=null}){Text(if(row.name.isBlank())stringResource(R.string.unknown_sender)else row.name);if(!row.reliable)Text(stringResource(R.string.uncertain_identity))} } }},confirmButton={TextButton(onClick={senderChoices=null}){Text(stringResource(R.string.close))}}) }
    sources?.let { rows -> AlertDialog(onDismissRequest={sources=null},title={Text(stringResource(R.string.provenance))},text={Column { Text(stringResource(R.string.latest_sources));LazyColumn { items(rows,key={it.id}) { row->Column { ArchiveVisuals(row); Text("${stringResource(kindLabel(row.kind))} · ${eventTime(row)}\n${visibleSnapshot(row.snapshot)}") } } } }},confirmButton={TextButton(onClick={sources=null}){Text(stringResource(R.string.close))}}) }
}

@Composable private fun PeoplePicker(people: PeopleBridge, include: List<String>, onDismiss: () -> Unit, onSelect: (PersonChoice) -> Unit) {
    var search by remember { mutableStateOf("") };var rows by remember { mutableStateOf(emptyList<PersonChoice>()) };var failure by remember { mutableStateOf(false) }
    LaunchedEffect(search, include) {
        val query = search
        trackArchiveOperation({ failure = it }) {
            rows = withContext(Dispatchers.IO) { (people.resolve(include) + people.search(query)).distinctBy { it.id } }
        }
    }
    AlertDialog(onDismissRequest=onDismiss,title={Text(stringResource(R.string.choose_person))},text={Column {
        com.gernalix.personalhub.core.ui.HubSearchField(search,{search=it},label=stringResource(R.string.search_people),singleLine=false)
        if(failure)Text(stringResource(R.string.archive_error))
        LazyColumn { items(rows,key={it.id}) { p->TextButton(onClick={onSelect(p)}){Text(p.label)} } }
    }},confirmButton={TextButton(onClick=onDismiss){Text(stringResource(R.string.close))}})
}

@Composable private fun MappingDialog(people: PeopleBridge,store: ConversationsStore,profile: String,target: Pair<String,String>,onDismiss: () -> Unit,onFailureChanged: (Boolean) -> Unit) {
    val scope=rememberCoroutineScope()
    var linked by remember { mutableStateOf(emptyList<String>()) };var resolved by remember { mutableStateOf(emptyList<PersonChoice>()) };var pick by remember { mutableStateOf(false) };var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        trackArchiveOperation(onFailureChanged) {
            val ids = withContext(Dispatchers.IO) { store.linked(profile, target.first, target.second) }
            linked = ids
            resolved = withContext(Dispatchers.IO) { people.resolve(ids) }
        }
    }
    AlertDialog(onDismissRequest=onDismiss,title={Text(stringResource(R.string.people_links))},text={Column {
        Text(stringResource(R.string.manual_link_help))
        LazyColumn {
            items(linked,key={it}) { id->Row {
                Text(resolved.firstOrNull{it.id==id}?.label ?: stringResource(R.string.person_unavailable),Modifier.weight(1f))
                TextButton(onClick = {
                    scope.launch {
                        trackArchiveOperation(onFailureChanged) {
                            withContext(Dispatchers.IO) { store.map(profile, id, target.first, target.second, false) }
                            reload++
                        }
                    }
                }) { Text(stringResource(R.string.unlink)) }
            } }
        }
        TextButton(onClick={pick=true}){Text(stringResource(R.string.add_person))}
    }},confirmButton={TextButton(onClick=onDismiss){Text(stringResource(R.string.close))}})
    if (pick) PeoplePicker(people, linked, onDismiss = { pick = false }) { choice ->
        scope.launch {
            trackArchiveOperation(onFailureChanged) {
                withContext(Dispatchers.IO) {
                    check(people.exists(profile, choice.id))
                    store.map(profile, choice.id, target.first, target.second, true)
                }
                reload++
                pick = false
            }
        }
    }
}
