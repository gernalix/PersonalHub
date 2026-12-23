package com.gernalix.personalhub.notifications.capsules.archive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.hubcontext.HubRecordTags
import com.gernalix.personalhub.core.hubcontext.HubValueHost
import kotlinx.coroutines.ensureActive
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.gernalix.personalhub.core.hubcontext.HubRoleLink
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubTimeFormat
import com.gernalix.personalhub.notifications.R
import com.gernalix.personalhub.notifications.api.NotificationsRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

@Composable
internal fun archiveActions(
    store: ArchiveStore, revision: Long, links: Set<ArchiveLink>,
): (ArchiveLink) -> (() -> Unit)? {
    var selected by remember { mutableStateOf<ArchiveLink?>(null) }
    var repeated by remember(store) { mutableStateOf(emptySet<ArchiveLink>()) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(store, revision, links) {
        trackArchiveOperation({ failed = it }) {
            repeated = withContext(Dispatchers.IO) { store.repeated(links) }
        }
    }
    selected?.let { link -> ArchiveResults(store, link, revision) { selected = null } }
    return { link -> if (!failed && link in repeated) ({ selected = link }) else null }
}

@Composable
internal fun EventFields(row: ArchiveEvent, action: (ArchiveLink) -> (() -> Unit)?, channel: Boolean = false) {
    val app = row.snapshot.value("package")
    val link = ArchiveLink(app, app = app, events = true)
    HubFieldFlow {
        HubRoleLink(HubFieldRole.Application, app, action(link), MaterialTheme.typography.bodyMedium)
        if (channel) row.channelLink()?.let { HubRoleLink(HubFieldRole.Channel, it.label, action(it)) }
        val context = LocalContext.current
        val kind = row.eventLink(context)
        HubRoleLink(HubFieldRole.Activity, kind.label, action(kind), MaterialTheme.typography.bodySmall)
        Text(eventTime(row), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (channel) row.properties(context).forEach { link ->
            HubRoleLink(link.field?.role, link.label, action(link), MaterialTheme.typography.bodyMedium)
        }
    }
}

private val phraseReader = Dispatchers.IO.limitedParallelism(2)

/** Keep the original text in the event detail. Only linked phrases are indivisible in the preview. */
@Composable
internal fun ArchiveText(
    text: String, lookup: ArchivePhraseLookup, onSelect: (String) -> Unit, style: TextStyle = LocalTextStyle.current,
) {
    var phrases by remember(lookup, text) { mutableStateOf(emptyList<ArchivePhrase>()) }
    LaunchedEffect(lookup, text) {
        trackArchiveOperation({ if (it) phrases = emptyList() }) {
            phrases = withContext(phraseReader) { lookup.visible(text) { coroutineContext.ensureActive() } }
        }
    }
    if (phrases.isEmpty()) {
        Text(text, style = style)
        return
    }
    val linkStyle = TextLinkStyles(style = SpanStyle(color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline))
    val measurer = rememberTextMeasurer()
    val effective = LocalTextStyle.current.merge(style)
    BoxWithConstraints {
        val width = constraints.maxWidth
        val labels = remember(measurer, effective, width, phrases) {
            phrases.map { phrase ->
                val label = phrase.words.replace(' ', '\u00a0')
                val measured = measurer.measure(label, effective, maxLines = 1, softWrap = false,
                    constraints = Constraints(maxWidth = width), overflow = TextOverflow.Ellipsis)
                if (measured.isLineEllipsized(0)) label.take(measured.getLineEnd(0, visibleEnd = true)) + "…"
                else label
            }
        }
        Text(buildAnnotatedString {
            var offset = 0
            phrases.forEachIndexed { index, phrase ->
                append(text.substring(offset, phrase.range.first))
                withLink(LinkAnnotation.Clickable("phrase-$offset", linkStyle) { onSelect(phrase.words) }) {
                    append(labels[index])
                }
                offset = phrase.range.last + 1
            }
            append(text.substring(offset))
        }, style = style)
    }
}

@Composable
internal fun rememberPhraseAction(store: ArchiveStore, revision: Long): (String) -> Unit {
    var selected by remember(store) { mutableStateOf<String?>(null) }
    selected?.let { phrase ->
        ArchiveResults(store, ArchiveLink(phrase, events = true, phrase = phrase), revision) { selected = null }
    }
    return { selected = it }
}

@Composable
private fun ArchiveResults(store: ArchiveStore, link: ArchiveLink, revision: Long, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var unavailable by remember { mutableStateOf(false) }
    val raw = remember(link) { ArchivePageState<ArchiveEvent, Long>() }
    val messages = remember(link) { ArchivePageState<MessageRow, MessageRow>() }
    val conversations = remember(store) { ConversationsStore(store) }
    val page = if (link.events) raw else messages
    if (link.phrase.isNotEmpty()) {
        val hits = remember(link, revision) { lazy { store.phraseEvents(link.phrase) } }
        LoadArchivePages(raw, revision, ArchiveEvent::id) { cursor ->
            val start = cursor?.toInt() ?: 0
            val stop = minOf(start + 100, hits.value.size)
            val rows = hits.value.subList(start, stop).mapNotNull(store::event)
            ArchiveQueryPage(rows, stop.toLong().takeIf { stop < hits.value.size })
        }
    } else if (link.events) {
        LoadArchivePages(raw, revision, ArchiveEvent::id) { store.relatedEvents(link, it) }
    } else {
        LoadArchivePages(messages, revision, MessageRow::id) { conversations.relatedPage(link, it) }
    }
    val owners = remember(raw.rows, messages.rows) {
        raw.rows.map { HubEntityRef("notifications", "event", it.id.toString()) } +
            messages.rows.map { HubEntityRef("notifications", "message", it.id.toString()) }
    }
    HubValueHost(revision = owners, load = { owners.forEach(::request) }) {
        HubInputDialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Text(link.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = close) { Text(stringResource(R.string.close)) }
                    }
                    if (unavailable) Text(stringResource(R.string.archive_error))
                    LazyColumn {
                        if (link.events) items(raw.rows, key = { it.id }) { row ->
                            ListItem(
                                headlineContent = { Text(row.snapshot.value("title").ifBlank { row.snapshot.value("package") }) },
                                supportingContent = {
                                    Column {
                                        val app = row.snapshot.value("package")
                                        Text("$app · ${eventTime(row)}", style = MaterialTheme.typography.bodySmall)
                                        val body = row.snapshot.value("text")
                                        val extended = row.snapshot.value("bigText")
                                        val visible = if (body.isBlank() || (link.phrase.isNotBlank() &&
                                            !body.contains(link.phrase, true) && extended.contains(link.phrase, true))) extended else body
                                        if (visible.isNotBlank()) Text(visible)
                                        HubRecordTags(HubEntityRef("notifications", "event", row.id.toString()))
                                    }
                                },
                                modifier = Modifier.clickable { context.startActivity(NotificationsRoute.eventIntent(context, row.id)) },
                            )
                        } else items(messages.rows, key = { it.id }) { m ->
                            ListItem(headlineContent = { Text(listOf(m.title, m.sender).filter(String::isNotBlank).distinct().joinToString(" · ")) },
                                supportingContent = {
                                    Column {
                                        Text(HubTimeFormat.dateTime(Instant.parse(m.time).toEpochMilli()) + " · " +
                                            m.text.ifBlank { stringResource(R.string.attachment_only) })
                                        HubRecordTags(HubEntityRef("notifications", "message", m.id.toString()))
                                    }
                                }, modifier = Modifier.clickable {
                                    scope.launch {
                                        trackArchiveOperation({ unavailable = it }) {
                                            val id = withContext(Dispatchers.IO) { checkNotNull(store.sourceEvent(m.id)) }
                                            context.startActivity(NotificationsRoute.eventIntent(context, id))
                                        }
                                    }
                                })
                        }
                        item {
                            when {
                                page.loading -> CircularProgressIndicator()
                                page.failed -> TextButton(onClick = page::retry) { Text(stringResource(R.string.retry)) }
                                page.hasMore -> TextButton(onClick = page::requestMore) { Text(stringResource(R.string.more)) }
                                page.rows.isEmpty() -> Text(stringResource(if (link.events) R.string.no_events else R.string.no_messages))
                            }
                        }
                    }
                }
            }
        }
    }
}
