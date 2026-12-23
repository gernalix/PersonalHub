package com.gernalix.personalhub.soldi

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ContextWrapper
import android.view.autofill.AutofillManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import com.gernalix.personalhub.core.ui.HubInputAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.PersonChoice
import com.gernalix.personalhub.core.ui.HubTimeFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import com.gernalix.personalhub.core.ui.HubOutlinedTextField as OutlinedTextField

@Composable
internal fun SoldiTopBar(
    tab: SoldiTab,
    onTab: (SoldiTab) -> Unit,
    onClose: () -> Unit,
    onSearch: () -> Unit,
    onViewOptions: () -> Unit,
    onMore: () -> Unit,
) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose) { Text("‹", fontSize = 24.sp) }
            Text("Finance", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onSearch) { Text("🔍") }
            TextButton(onClick = onViewOptions) { Text("◉") }
            TextButton(onClick = onMore) { Text("⋮", fontSize = 20.sp) }
        }
        Row(Modifier.fillMaxWidth()) {
            listOf(
                SoldiTab.TRANSACTIONS to "Transazioni",
                SoldiTab.OVERVIEW to "Overview",
                SoldiTab.STATISTICS to "Statistiche",
                SoldiTab.CHARTS to "Grafici",
                SoldiTab.CALENDAR to "Calendario",
            ).forEach { (value, label) ->
                TextButton(
                    onClick = { onTab(value) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 1.dp),
                ) {
                    Text(
                        label,
                        fontSize = 10.sp,
                        maxLines = 1,
                        color = if (tab == value) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider()
    }
}

@Composable
internal fun SoldiBottomBar(selected: BottomDestination, onSelect: (BottomDestination) -> Unit) {
    NavigationBar {
        listOf(
            BottomDestination.HOME to "Home",
            BottomDestination.ACCOUNTS to "Accounts",
            BottomDestination.CARDS to "Cards",
            BottomDestination.RECURRENCES to "Recurring transactions",
            BottomDestination.MORE to "Other",
        ).forEach { (destination, label) ->
            NavigationBarItem(
                selected = selected == destination,
                onClick = { onSelect(destination) },
                icon = {
                    Text(
                        when (destination) {
                            BottomDestination.HOME -> "⌂"
                            BottomDestination.ACCOUNTS -> "▣"
                            BottomDestination.CARDS -> "▤"
                            BottomDestination.CATEGORIES -> "◇"
                            BottomDestination.RECURRENCES -> "↻"
                            BottomDestination.BANKS -> "B"
                            BottomDestination.GMAIL -> "@"
                            BottomDestination.SUBSCRIPTIONS -> "↻"
                            BottomDestination.MORE -> "≡"
                        },
                    )
                },
                label = { Text(label, fontSize = 10.sp) },
            )
        }
    }
}

@Composable
internal fun EditorHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("‹", fontSize = 24.sp) }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
    HorizontalDivider()
}

@Composable
internal fun MonthHeader(month: YearMonth, onMonth: (YearMonth) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onMonth(month.minusMonths(1)) }) { Text("‹", fontSize = 22.sp) }
        Text(
            HubTimeFormat.yearMonth(month, "MMMM yyyy"),
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            fontWeight = FontWeight.SemiBold,
        )
        TextButton(onClick = { onMonth(month.plusMonths(1)) }) { Text("›", fontSize = 22.sp) }
    }
}

@Composable
internal fun MonthTitle(month: YearMonth) {
    Text(HubTimeFormat.yearMonth(month, "MMMM yyyy"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
internal fun ViewOptionsDialog(value: ViewOptions, onChange: (ViewOptions) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Display Options") },
        text = {
            Column {
                CheckOption("Show daily balance", "Balance after transactions on that day", value.dailyBalance) { onChange(value.copy(dailyBalance = it)) }
                CheckOption("Hide future transactions", "Does not show future transactions in the list", value.hideFuture) { onChange(value.copy(hideFuture = it)) }
                CheckOption("Exclude transfers from cash flow", "Transfers between your accounts are excluded from income and expenses", value.ignoreTransfers) { onChange(value.copy(ignoreTransfers = it)) }
                CheckOption("Show amounts in the account currency", "Each amount shall remain in the original currency of the account", value.showAccountCurrency) { onChange(value.copy(showAccountCurrency = it)) }
                CheckOption("Group by day", "Show a daily card with progressive balance", value.groupByDay) { onChange(value.copy(groupByDay = it)) }
            }
        },
        confirmButton = { Button(onClick = onClose) { Text("OK") } },
    )
}

@Composable
private fun CheckOption(title: String, subtitle: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.Top) {
        Checkbox(checked, onChecked)
        Column(Modifier.padding(top = 4.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun AccountField(
    accounts: List<FinanceAccount>,
    selectedId: String?,
    label: String = "Conto",
    onSelect: (FinanceAccount) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val selected = accounts.find { it.id == selectedId }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
            Text(label, style = MaterialTheme.typography.labelSmall)
            Text(selected?.accountLabel() ?: "Select")
        }
        Text("⌄")
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            LazyColumn {
                items(accounts, key = { it.id }) { account ->
                    ListItem(
                        headlineContent = { Text(account.accountLabel()) },
                        modifier = Modifier.clickable { onSelect(account); open = false },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
internal fun CurrencyField(value: String, currencies: List<String>, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.widthIn(min = 100.dp)) { Text(currencyLabel(value).ifBlank { "Currency" }) }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Currency") },
        text = {
            LazyColumn {
                items((currencies + listOf("DKK", "EUR", "USD", "GBP")).distinct().sorted()) { code ->
                    Text(currencyLabel(code), Modifier.fillMaxWidth().clickable { onChange(code); open = false }.padding(12.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
internal fun PersonAutocomplete(people: List<PersonChoice>, personId: Long?, onSelect: (Long?) -> Unit) {
    val selected = people.find { it.id == personId }
    var query by remember(personId, selected?.name) { mutableStateOf(selected?.name.orEmpty()) }
    var focused by remember { mutableStateOf(false) }
    Column {
        com.gernalix.personalhub.core.ui.HubSearchField(
            value = query,
            onValueChange = {
                query = it
                if (selected?.name?.equals(it, ignoreCase = true) != true) onSelect(null)
            },
            label = "Persona",
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        )
        if (focused && query.isNotBlank()) {
            people.filter { it.name.contains(query, ignoreCase = true) && it.id != personId }.take(5).forEach { person ->
                ListItem(
                    headlineContent = { Text(person.name) },
                    leadingContent = {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(30.dp)) {
                            Box(contentAlignment = Alignment.Center) { Text(person.name.firstOrNull()?.uppercase() ?: "P") }
                        }
                    },
                    modifier = Modifier.clickable {
                        query = person.name
                        onSelect(person.id)
                        focused = false
                    },
                )
            }
        }
    }
}

@Composable
internal fun SuggestionField(
    label: String,
    value: String,
    suggestions: List<String>,
    multiple: Boolean = false,
    onChange: (String) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val query = (if (multiple) value.substringAfterLast(',') else value).trim()
    Column {
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            label = { Text(label) },
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            singleLine = true,
        )
        if (focused && query.isNotBlank()) {
            suggestions.asSequence()
                .filter { it.contains(query, ignoreCase = true) }
                .filterNot { candidate -> multiple && value.split(',').any { it.trim().equals(candidate, ignoreCase = true) } }
                .distinct()
                .take(4)
                .forEach { suggestion ->
                    TextButton(onClick = {
                        onChange(
                            if (multiple && value.contains(',')) value.substringBeforeLast(',') + ", " + suggestion
                            else suggestion,
                        )
                    }) { Text(suggestion, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
        }
    }
}

@Composable
internal fun DateTimeButton(label: String, value: String, onChange: (String) -> Unit) {
    val context = LocalContext.current
    OutlinedButton(
        onClick = { pickDateTime(context, Instant.parse(value), onChange) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
            Text(label, style = MaterialTheme.typography.labelSmall)
            Text(formatDateTime(value))
        }
    }
}

@Composable
internal fun LocalDateButton(label: String, value: String?, allowClear: Boolean = false, onChange: (String?) -> Unit) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(
            onClick = {
                val initial = value?.let(LocalDate::parse) ?: LocalDate.now()
                DatePickerDialog(
                    context.withoutPickerAutofill(),
                    { _, y, m, d -> onChange(LocalDate.of(y, m + 1, d).toString()) },
                    initial.year,
                    initial.monthValue - 1,
                    initial.dayOfMonth,
                ).show()
            },
            modifier = Modifier.weight(1f),
        ) { Text("$label: ${value ?: "—"}") }
        if (allowClear && value != null) TextButton(onClick = { onChange(null) }) { Text("×") }
    }
}

internal fun formatDateTime(iso: String): String = formatDateTime(Instant.parse(iso).toEpochMilli())
internal fun formatDateTime(epochMs: Long): String = HubTimeFormat.pattern(epochMs, "dd/MM/yyyy HH:mm")

private fun Context.withoutPickerAutofill(): Context {
    val autofillService = getSystemServiceName(AutofillManager::class.java)
    return object : ContextWrapper(this) {
        // Framework pickers own private text fields, including the time picker's keyboard mode.
        override fun getSystemService(name: String): Any? =
            if (name == autofillService) null else super.getSystemService(name)
    }
}

internal fun pickDateTime(context: Context, initial: Instant, onResult: (String) -> Unit) {
    val current = initial.atZone(ZoneId.systemDefault())
    DatePickerDialog(
        context.withoutPickerAutofill(),
        { _, year, month, day ->
            TimePickerDialog(
                context.withoutPickerAutofill(),
                { _, hour, minute ->
                    onResult(
                        LocalDate.of(year, month + 1, day)
                            .atTime(hour, minute)
                            .atZone(ZoneId.systemDefault())
                            .toInstant()
                            .toString(),
                    )
                },
                current.hour,
                current.minute,
                android.text.format.DateFormat.is24HourFormat(context),
            ).show()
        },
        current.year,
        current.monthValue - 1,
        current.dayOfMonth,
    ).show()
}
