package com.gernalix.personalhub.core.hubcontext

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gernalix.personalhub.core.ui.HubInputDialog
import com.gernalix.personalhub.core.ui.HubFieldRole
import com.gernalix.personalhub.core.ui.HubFieldFlow
import com.gernalix.personalhub.core.ui.HubFieldGroup
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.gernalix.personalhub.contracts.database.HubEntityRef
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.ui.HubTimeFormat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*

class HubValueScope internal constructor(
    val index: HubValueIndex,
    private val select: (HubValue) -> Unit,
) {
    fun action(value: HubValue?): (() -> Unit)? =
        if (value != null && index.repeated(value)) ({ select(value) }) else null

    internal fun selectDay(value: HubValue) = select(value)
}

val LocalHubValues = compositionLocalOf { HubValueScope(HubValueIndex.Empty) {} }

private fun profileChanges(): Flow<Unit> = callbackFlow {
    val observer: () -> Unit = { trySend(Unit) }
    DatabaseGate.addMutationObserver(observer)
    awaitClose { DatabaseGate.removeMutationObserver(observer) }
}

/** One projection per visible screen, never a query per row. Changes and resumes rebuild it off the UI thread. */
@Composable
fun HubValueHost(
    revision: Any? = Unit,
    shared: Boolean = true,
    onOpen: (HubEntityRef) -> Boolean = { false },
    load: suspend HubValueBuilder.(Context) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val profile = remember(context) { DatabaseProfiles.activeProfileId(context) }
    var selected by remember(profile) { mutableStateOf<HubValue?>(null) }
    var index by remember(profile) { mutableStateOf(HubValueIndex.Empty) }
    val currentLoad by rememberUpdatedState(load)
    LaunchedEffect(owner, profile, revision, shared) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val updates = if (shared) HubContextRuntime.valueSources.mapNotNull { it.changes } else emptyList()
            (updates + profileChanges()).merge().onStart { emit(Unit) }.conflate().collect {
                index = withContext(Dispatchers.IO) {
                    if (profile != DatabaseProfiles.activeProfileId(context)) return@withContext HubValueIndex.Empty
                    val builder = HubValueBuilder()
                    try {
                        currentLoad(builder, context)
                        builder.includeCalendar(context)
                        if (shared) builder.includeSharedValues(context, profile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        builder.incomplete = true
                    }
                    if (profile == DatabaseProfiles.activeProfileId(context)) builder.build() else HubValueIndex.Empty
                }
            }
        }
    }
    val scope = remember(index) { HubValueScope(index) { selected = it } }
    CompositionLocalProvider(LocalHubValues provides scope) {
        content()
        selected?.let { value ->
            key(value.key) {
                val date = value.day()
                if (date != null) {
                    HubValueHost(revision = index, onOpen = onOpen, load = {
                        loadDay(it, profile, date, index, checkOnly = false)
                    }) {
                        HubValueDialog(value, LocalHubValues.current.index, profile, onOpen) { selected = null }
                    }
                } else HubValueDialog(value, index, profile, onOpen) { selected = null }
            }
        }
    }
}

private val lineBreaks = Regex("""[\r\n\u0085\u2028\u2029]+""")
private fun String.singleLineValue() = replace(lineBreaks, " ")

/** A single value is indivisible. A wrapping parent moves the whole value to the next line. */
@Composable
private fun LinkedLabel(
    label: AnnotatedString, modifier: Modifier, style: TextStyle, color: Color,
    decoration: TextDecoration? = null,
) {
    Text(label, modifier, style = style, color = color, textDecoration = decoration,
        softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Shared with Finance, History and paged archives which own their own result screens. */
@Composable
fun HubLinkedText(
    text: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE, decoration: TextDecoration = TextDecoration.None,
) {
    if (onClick == null) {
        Text(text, modifier, style = style, color = color, textDecoration = decoration,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    } else {
        LinkedLabel(AnnotatedString(text.singleLineValue()), modifier.clickable(role = Role.Button, onClick = onClick),
            style, MaterialTheme.colorScheme.primary, TextDecoration.combine(listOf(decoration, TextDecoration.Underline)))
    }
}

@Composable
fun HubValueText(
    text: String, value: HubValue?, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified, maxLines: Int = Int.MAX_VALUE, described: Boolean = false,
) {
    val scope = LocalHubValues.current
    val click = scope.action(value) ?: if (value?.field == "calendar.date") dayAction(scope,value) else null
    val role = if (described) value?.role() else null
    HubFieldGroup(role, role?.let { stringResource(roleDescription(it)) }) {
        if (value?.personalTag == true && click != null) HubPersonalTag(text, click, modifier)
        else HubLinkedText(text, click, modifier, style, color, maxLines)
    }
}

private val dayReader = Dispatchers.IO.limitedParallelism(2)

@Composable
private fun dayAction(scope: HubValueScope, value: HubValue): (() -> Unit)? {
    val day = remember(value.key) { value.day() } ?: return null
    val context = LocalContext.current.applicationContext
    val profile = remember(context) { DatabaseProfiles.activeProfileId(context) }
    val repeated by key(scope,day,profile) {
        produceState(false) {
            this.value = withContext(dayReader) {
                try {
                    val builder = HubValueBuilder()
                    builder.loadDay(context,profile,day,scope.index,checkOnly = true)
                    builder.records.size >= 2 && profile == DatabaseProfiles.activeProfileId(context)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
            }
        }
    }
    return if (repeated) ({ scope.selectDay(value) }) else null
}

@Composable
fun HubPersonalTag(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AssistChip(onClick = onClick, modifier = modifier, shape = RoundedCornerShape(50),
        label = { LinkedLabel(AnnotatedString("#" + label.trimStart('#').singleLineValue()),
            Modifier, LocalTextStyle.current, Color.Unspecified) })
}

/** Display only actual personal tags belonging to this record. Keep the accent for linked fields. */
@Composable
fun HubRecordTags(owner: HubEntityRef, modifier: Modifier = Modifier) {
    val tags = LocalHubValues.current.index.fields(owner).filter { it.personalTag }.distinctBy { it.key }
    if (tags.isEmpty()) return
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        tags.forEach { HubValueText(it.label, it, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
    }
}

/** Wrap between values. Body copy keeps its natural wrapping, links are independent tap targets. */
@Composable
fun HubLinkedParts(
    parts: List<Pair<String, (() -> Unit)?>>, modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified, maxLines: Int = Int.MAX_VALUE,
) {
    if (parts.none { it.second != null }) {
        Text(parts.joinToString("") { it.first }, modifier, style = style, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        return
    }
    val spaced = parts.any { it.second == null && it.first.trim() == "·" }
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(if (spaced) 18.dp else 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        parts.forEach { (text, action) ->
            val part = if (action != null) text else text.trim().trim('·', ',', '“', '”').trim()
            if (part.isNotEmpty()) HubLinkedText(part, action, style = style, color = color, maxLines = maxLines)
        }
    }
}

@Composable
fun HubValueLine(
    values: List<HubValue>, modifier: Modifier = Modifier, separator: String = " · ",
    style: TextStyle = MaterialTheme.typography.bodyMedium, maxLines: Int = Int.MAX_VALUE,
) {
    if (values.isEmpty()) return
    if (separator != " · ") {
        val scope = LocalHubValues.current
        HubLinkedParts(buildList {
            values.forEachIndexed { index, value ->
                if (index > 0) add(separator to null)
                add(value.label to scope.action(value))
            }
        }, modifier, style, maxLines = maxLines)
    } else HubFieldFlow(modifier) {
        values.forEach { HubDescribedValue(it, style, maxLines = maxLines) }
    }
}

/** Visual roles do not take part in the key. A person keeps the same symbol in every module. */
fun hubEntityRole(module: String, kind: String? = null): HubFieldRole? = when (module) {
    "people" -> HubFieldRole.Person
    "places" -> HubFieldRole.Place
    "timer" -> when (kind) {
        "quick_event_template", "quick_event_entry" -> HubFieldRole.Event
        "quick_event_macro" -> HubFieldRole.Macro
        else -> HubFieldRole.Timer
    }
    "substances" -> if (kind == "macro") HubFieldRole.Macro else HubFieldRole.Prescription
    "shipments" -> HubFieldRole.Delivery
    "since_when" -> HubFieldRole.Counter
    "soldi" -> if (kind == "line_item") HubFieldRole.Product else HubFieldRole.Currency
    "notifications" -> HubFieldRole.Conversation
    "hub" -> if (kind == "resource") HubFieldRole.Resource else null
    else -> null
}

private fun HubValue.role(): HubFieldRole? = when (field) {
    "carrier" -> HubFieldRole.Delivery
    "notification.channel" -> HubFieldRole.Channel
    "notification.title", "notification.event" -> HubFieldRole.Reminder
    "notification.entity" -> HubFieldRole.Type
    "notification.early", "interaction.before", "interaction.after" -> HubFieldRole.Clock
    "shipment.history", "timer.state", "place.fence", "substances.state", "history.status" -> HubFieldRole.Status
    "shipment.sender", "people.emailDomain" -> HubFieldRole.Mail
    "shipment.domain", "link.domain", "link.resource", "people.site" -> HubFieldRole.Resource
    "prescription.date", "shipment.eta", "shipment.deadline", "people.born" -> HubFieldRole.Date
    "shipment.notifications", "alert.scope", "alert.match", "alert.trigger", "alert.mode", "alert.frequency" -> HubFieldRole.Reminder
    "shipment.origin", "people.source", "place.source", "timeline.source", "history.source" -> HubFieldRole.Source
    "shipment.point", "place.alias", "place.name" -> HubFieldRole.Place
    "people.firstName", "people.lastName", "people.nickname", "people.verified" -> HubFieldRole.Person
    "people.dial", "people.phone" -> HubFieldRole.Phone
    "people.platform", "notification.app" -> HubFieldRole.Application
    "people.definition", "event.definition", "event.type" -> HubFieldRole.Custom
    "place.radius", "stock.unit", "substances.unit" -> HubFieldRole.Measure
    "trip.start", "trip.end", "trip.mode", "trip.provider", "trip.distance" -> HubFieldRole.Travel
    "timer.chain", "timer.position" -> HubFieldRole.Timer
    "timer.start", "timer.end", "timer.planned", "notification.time", "notification.delay" -> HubFieldRole.Clock
    "substances.time", "substances.weekday", "substances.frequency", "prescription.frequency" -> HubFieldRole.Schedule
    "history.field", "history.before", "history.after" -> HubFieldRole.Changed
    "status" -> HubFieldRole.Status
    "order" -> HubFieldRole.Order
    "pickup", "place", "address.place" -> HubFieldRole.Place
    "partner", "doctor", "contact" -> HubFieldRole.Person
    "session", "timer.activity" -> HubFieldRole.Timer
    "template", "event.name", "timeline.type" -> HubFieldRole.Event
    "macro" -> HubFieldRole.Macro
    "substance", "target", "substances" -> HubFieldRole.Prescription
    "dose" -> HubFieldRole.Dose
    "substances.prn" -> HubFieldRole.AsNeeded
    "stock.type", "place.type", "substances.type" -> HubFieldRole.Type
    "place.brand" -> HubFieldRole.Chain
    "company" -> HubFieldRole.Company
    "nationality" -> HubFieldRole.Nationality
    "age" -> HubFieldRole.Age
    "module" -> HubFieldRole.Module
    "rating" -> HubFieldRole.Rating
    "enjoyment" -> HubFieldRole.Enjoyment
    "group" -> HubFieldRole.Group
    "video" -> HubFieldRole.Video
    "audio" -> HubFieldRole.Audio
    "linked", "source", "related", "destination" -> ref?.let { hubEntityRole(it.moduleId, it.entityKind) }
    else -> when {
        field.startsWith("calendar.") -> if (field in setOf("calendar.clock", "calendar.hour", "calendar.period", "calendar.duration", "calendar.gap"))
            HubFieldRole.Clock else HubFieldRole.Date
        field.startsWith("counter.") -> HubFieldRole.Counter
        field.startsWith("encounter.") -> HubFieldRole.Practice
        field.startsWith("visit.") -> HubFieldRole.Activity
        field.startsWith("prescription.") || field.startsWith("interaction.") -> HubFieldRole.Prescription
        field.endsWith(".road") -> HubFieldRole.Street
        field.endsWith(".building") -> HubFieldRole.Building
        field.endsWith(".neighbourhood") -> HubFieldRole.Neighbourhood
        field.endsWith(".country") -> HubFieldRole.Country
        field.endsWith(".city") -> HubFieldRole.City
        field == "people.custom" || field.startsWith("event.field.") -> HubFieldRole.Custom
        else -> null
    }
}

@Composable
fun HubDescribedValue(
    value: HubValue, style: TextStyle = MaterialTheme.typography.bodyMedium,
    maxLines: Int = Int.MAX_VALUE, color: Color = Color.Unspecified,
) {
    if (value.captionRes == 0) {
        HubValueText(value.label, value, style = style, color = color, maxLines = maxLines, described = true)
    } else Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(value.captionRes), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        HubValueText(value.label, value, style = style, color = color, maxLines = maxLines, described = true)
    }
}

@Composable
fun HubRoleLink(
    role: HubFieldRole?, text: String, action: (() -> Unit)?,
    style: TextStyle = MaterialTheme.typography.bodyMedium, color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
) {
    HubFieldGroup(role, role?.let { stringResource(roleDescription(it)) }) {
        HubLinkedText(text, action, style = style, color = color, maxLines = maxLines)
    }
}

private fun roleDescription(role: HubFieldRole): Int = when (role) {
    HubFieldRole.Delivery -> R.string.hub_role_carrier
    HubFieldRole.Status -> R.string.hub_role_status
    HubFieldRole.Order -> R.string.hub_role_order
    HubFieldRole.Person -> R.string.hub_role_person
    HubFieldRole.Place -> R.string.hub_role_place
    HubFieldRole.Country -> R.string.hub_role_country
    HubFieldRole.Company -> R.string.hub_role_company
    HubFieldRole.Type -> R.string.hub_role_type
    HubFieldRole.Chain -> R.string.hub_role_brand
    HubFieldRole.Event -> R.string.hub_role_event
    HubFieldRole.Timer -> R.string.hub_value_timer
    HubFieldRole.Prescription -> R.string.hub_role_substance
    HubFieldRole.Street -> R.string.hub_role_street
    HubFieldRole.Building -> R.string.hub_role_building
    HubFieldRole.Neighbourhood -> R.string.hub_role_neighbourhood
    HubFieldRole.City -> R.string.hub_role_city
    HubFieldRole.Nationality -> R.string.hub_role_nationality
    HubFieldRole.Age -> R.string.hub_role_age
    HubFieldRole.Custom -> R.string.hub_role_custom
    HubFieldRole.Macro -> R.string.hub_role_macro
    HubFieldRole.Dose -> R.string.hub_role_dose
    HubFieldRole.AsNeeded -> R.string.hub_role_asneeded
    HubFieldRole.Rating -> R.string.hub_role_rating
    HubFieldRole.Enjoyment -> R.string.hub_role_enjoyment
    HubFieldRole.Practice -> R.string.hub_role_practice
    HubFieldRole.Group -> R.string.hub_role_group
    HubFieldRole.Video -> R.string.hub_role_video
    HubFieldRole.Audio -> R.string.hub_role_audio
    HubFieldRole.Sender -> R.string.hub_role_sender
    HubFieldRole.Channel -> R.string.hub_role_channel
    HubFieldRole.Module -> R.string.hub_role_module
    HubFieldRole.Operation -> R.string.hub_role_operation
    HubFieldRole.Record -> R.string.hub_role_record
    HubFieldRole.Counter -> R.string.hub_role_counter
    HubFieldRole.Date -> R.string.hub_role_date
    HubFieldRole.Clock -> R.string.hub_role_clock
    HubFieldRole.Resource -> R.string.hub_role_resource
    HubFieldRole.Mail -> R.string.hub_role_mail
    HubFieldRole.Phone -> R.string.hub_role_phone
    HubFieldRole.Travel -> R.string.hub_role_travel
    HubFieldRole.Reminder -> R.string.hub_role_reminder
    HubFieldRole.Source -> R.string.hub_role_source
    HubFieldRole.Activity -> R.string.hub_role_activity
    HubFieldRole.Measure -> R.string.hub_role_measure
    HubFieldRole.Schedule -> R.string.hub_role_schedule
    HubFieldRole.Changed -> R.string.hub_role_changed
    HubFieldRole.Conversation -> R.string.hub_role_conversation
    HubFieldRole.Application -> R.string.hub_role_application
    HubFieldRole.Card -> R.string.hub_role_card
    HubFieldRole.Account -> R.string.hub_role_account
    HubFieldRole.Currency -> R.string.hub_role_currency
    HubFieldRole.Category -> R.string.hub_role_category
    HubFieldRole.Product -> R.string.hub_role_product
}

/** Fields behind a disclosure on dense cards, directly visible when the record is open. */
@Composable
fun HubRelatedFields(owner: HubEntityRef, expanded: Boolean = false, except: Set<String> = emptySet()) {
    val index = LocalHubValues.current.index
    val values = index.fields(owner).filter { it.captionRes != 0 && it.field !in except && !it.personalTag }
    if (expanded) HubValueLine(values) else HubValueDetails(values)
}

@Composable
fun HubValueDetails(values: List<HubValue>, modifier: Modifier = Modifier) {
    if (values.isEmpty()) return
    var expanded by remember(values) { mutableStateOf(false) }
    Column(modifier) {
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 0.dp)) {
            Text(stringResource(if (expanded) R.string.hub_value_hide else R.string.hub_value_details))
        }
        if (expanded) HubFieldFlow {
            values.forEach { HubDescribedValue(it) }
        }
    }
}

@Composable
private fun HubValueDialog(
    value: HubValue, index: HubValueIndex, profile: String,
    onOpen: (HubEntityRef) -> Boolean, dismiss: () -> Unit,
) {
    val rows = index.matches(value.key)
    val groups = remember(rows) { rows.groupBy { it.groupModule } }
    val sections = remember(value.key) { HubResultSections() }
    HubInputDialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        if (value.captionRes != 0) Text(stringResource(value.captionRes),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (value.personalTag) "#" + value.label.trimStart('#') else value.label,
                            style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.hub_value_close)) }
                }
                if (index.incomplete) Text(stringResource(R.string.hub_value_partial))
                if (groups.isEmpty()) Text(stringResource(R.string.hub_value_empty))
                LazyColumn(state = sections.listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                    groups.forEach { (module, records) ->
                        hubValueGroup(sections, module, records, profile, onOpen, dismiss)
                    }
                }
            }
        }
    }
}

fun hubModuleTitle(module: String): Int = when (module) {
        "people" -> R.string.hub_value_people
        "places" -> R.string.hub_value_places
        "timer" -> R.string.hub_value_timer
        "substances" -> R.string.hub_value_substances
        "sesso" -> R.string.hub_value_sesso
        "shipments" -> R.string.hub_value_shipments
        "notifications" -> R.string.hub_value_notifications
        "soldi" -> R.string.hub_value_soldi
        "since_when" -> R.string.hub_value_counter
        "countdown" -> com.gernalix.personalhub.core.ui.R.string.countdown_title
        "alerts" -> R.string.hub_value_alerts
        else -> R.string.hub_value_other
    }

@Composable
fun HubValueResult(
    row: HubValueRecord, profile: String, onOpen: (HubEntityRef) -> Boolean = { false }, dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var unavailable by remember(row.ref) { mutableStateOf(false) }
    val target = row.destination
    val detail = listOfNotNull(row.at?.let { HubTimeFormat.dateTime(it) }, row.detail?.takeIf(String::isNotBlank)).joinToString(" · ")
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(row.title) },
        supportingContent = {
            Column {
                if (detail.isNotEmpty()) Text(detail)
                HubRecordTags(row.ref)
                if (unavailable) Text(stringResource(R.string.hub_value_unavailable))
            }
        },
        modifier = if (target == null) Modifier else Modifier.clickable {
            scope.launch {
                if (DatabaseProfiles.activeProfileId(context) != profile) { dismiss(); return@launch }
                try {
                    if (!onOpen(target)) {
                        val intent = withContext(Dispatchers.IO) {
                            HubContextRuntime.valueSources.firstNotNullOfOrNull { it.intent(context, profile, target) }
                                ?: HubContextRuntime.adapter(target.moduleId, target.entityKind).openTarget(target.canonicalId)?.let {
                                    Intent(Intent.ACTION_VIEW, Uri.parse(it.uri)).apply {
                                        setPackage(context.packageName)
                                        it.activityClassName?.let { name -> setClassName(context.packageName, name) }
                                    }
                                }
                        }
                        if (intent == null || profile != DatabaseProfiles.activeProfileId(context)) {
                            unavailable = true
                            return@launch
                        }
                        context.startActivity(intent)
                    }
                    dismiss()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { unavailable = true }
            }
        },
    )
}
