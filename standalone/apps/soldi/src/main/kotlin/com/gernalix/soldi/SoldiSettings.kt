package com.gernalix.soldi

import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gernalix.common.settings.*
import com.gernalix.common.storage.EpochMillis
import com.gernalix.common.storage.ProfileStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object SoldiSettings : ProductSettings {
    override val title = R.string.bank_title
    override val summary = R.string.bank_summary
    override val schema: com.gernalix.common.storage.ProductSchema = SoldiSchema
    private var instance: BankCoordinator? = null

    @Synchronized internal fun coordinator(host: SettingsApplication): BankCoordinator =
        instance ?: BankCoordinator(host, host.backups.profiles, BankAccess(host, BuildConfig.BANK_SERVICE),
            ReadOnlyBankApi(), WorkSchedule(host)).also { instance = it }

    override fun onStart(host: SettingsApplication) = coordinator(host).reconcile()

    @Composable override fun Content(profiles: ProfileStore, profileId: String, scope: String) {
        val app = LocalContext.current.applicationContext as SettingsApplication
        val controller = remember(app) { coordinator(app) }
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.context as? Activity)?.window
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val secure = window != null && window.attributes.flags and flag == 0 &&
                (!BuildConfig.DEBUG || BuildConfig.BANK_SERVICE.isNotEmpty())
            if (secure) window.addFlags(flag)
            onDispose { if (secure) window.clearFlags(flag) }
        }
        BankScreen(controller, profileId, scope)
    }
}

private enum class Dialog { CONNECT, AUTOMATIC, DISCONNECT, CLEAR }

@Composable
internal fun BankScreen(controller: BankCoordinator, profile: String, scope: String) {
    var filter by remember { mutableStateOf(BankFilter()) }
    var state by remember { mutableStateOf<BankState?>(null) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<Dialog?>(null) }
    var time by remember { mutableLongStateOf(EpochMillis.now()) }
    val version by controller.version.collectAsStateWithLifecycle()
    val tasks = rememberCoroutineScope()
    LaunchedEffect(profile, scope, version, filter) {
        try {
            val query = filter
            state = withContext(Dispatchers.IO) { controller.state(profile, scope, query) }
            time = EpochMillis.now()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { state = null; error = true }
    }
    val data = state
    LaunchedEffect(data?.eligibleMs) {
        val deadline = data?.eligibleMs ?: return@LaunchedEffect
        while (deadline > time) {
            delay((deadline - time).coerceIn(1000L, 60000L))
            time = EpochMillis.now()
        }
    }
    if (error) Detail(stringResource(R.string.bank_error), true)
    if (data == null) {
        if (!error) LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }

    fun run(action: () -> Unit) {
        if (busy) return
        busy = true
        error = false
        tasks.launch {
            try { withContext(Dispatchers.IO) { action() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }

    Panel(highlight = true) {
        Text(stringResource(if (data.connected) R.string.bank_on else R.string.bank_off),
            style = MaterialTheme.typography.titleLarge)
        if (!data.connected) Detail(stringResource(R.string.bank_help))
        if (controller.serviceHost == null) {
            Detail(stringResource(R.string.bank_unavailable_build))
        } else {
            Detail(stringResource(R.string.bank_host, controller.serviceHost))
            if (!data.connected) Action(R.string.bank_connect, !busy, primary = true) { dialog = Dialog.CONNECT }
        }
        if (data.result == BankResult.RECONNECT) Detail(stringResource(R.string.bank_auth), true)
    }
    Panel {
        Toggle(stringResource(R.string.bank_auto), data.automatic, data.connected && !busy) {
            if (it) dialog = Dialog.AUTOMATIC else run { controller.automatic(scope, false) }
        }
        Detail(stringResource(R.string.bank_auto_description))
        if (!data.connected) Detail(stringResource(R.string.bank_auto_disabled))
        if (data.connected) {
            val due = data.eligibleMs <= time
            if (data.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            data.lastSuccessMs?.let { Detail(stringResource(R.string.bank_last, EpochMillis.display(it))) }
            val status = when (data.result) {
                BankResult.SAVED -> R.string.bank_saved
                BankResult.UNCHANGED -> R.string.bank_same
                BankResult.LIMITED -> R.string.bank_limit
                BankResult.OFFLINE -> R.string.bank_offline
                BankResult.INCOMPLETE -> R.string.bank_incomplete
                BankResult.INVALID, BankResult.UNAVAILABLE -> R.string.bank_failed
                else -> null
            }
            if (status != null) Detail(stringResource(status), data.result !in listOf(BankResult.SAVED, BankResult.UNCHANGED))
            if (!due) Detail(stringResource(R.string.bank_wait, EpochMillis.display(data.eligibleMs)))
            Action(R.string.bank_now, !busy && !data.running && due, primary = true) {
                run { controller.pull(automatic = false, expectedScope = scope) }
            }
            Action(R.string.bank_disconnect, !busy) { dialog = Dialog.DISCONNECT }
        }
    }
    if (data.data.fetchedAtMs != null) {
        key(data.data.fetchedAtMs) { SavedReading(data.data, filter) { filter = it } }
        if (!data.connected) Action(R.string.bank_clear, !busy && !data.running) { dialog = Dialog.CLEAR }
    } else Detail(stringResource(R.string.bank_new))

    val dismiss = { dialog = null }
    when (dialog) {
        Dialog.CONNECT -> Prompt(stringResource(R.string.bank_connect), R.string.bank_token, R.string.bank_connect,
            dismiss, detail = stringResource(R.string.bank_warning), secret = true, error = R.string.bank_token_error,
            valid = ::validBearer) { token -> run { controller.connect(scope, token) } }
        Dialog.AUTOMATIC -> Confirm(stringResource(R.string.bank_auto_confirm), stringResource(R.string.bank_consent),
            R.string.bank_enable, dismiss) { run { controller.automatic(scope, true) } }
        Dialog.DISCONNECT -> Confirm(stringResource(R.string.bank_disconnect), stringResource(R.string.bank_disconnect_copy),
            R.string.bank_disconnect, dismiss) { run { controller.disconnect(scope) } }
        Dialog.CLEAR -> Confirm(stringResource(R.string.bank_clear), stringResource(R.string.bank_delete_text),
            R.string.bank_clear, dismiss) { run { controller.clear(profile, scope) } }
        null -> Unit
    }
}

@Composable
private fun statusLabel(status: String) = when (status) {
    "BOOK" -> stringResource(R.string.bank_booked)
    "PDNG" -> stringResource(R.string.bank_pending)
    else -> status
}

@Composable
private fun SavedReading(data: BankOverview, filter: BankFilter, update: (BankFilter) -> Unit) {
    Heading(R.string.bank_reading)
    Detail(stringResource(R.string.bank_reference, EpochMillis.display(checkNotNull(data.fetchedAtMs)),
        EpochMillis.display(checkNotNull(data.pulledAtMs))))
    Text(stringResource(R.string.bank_count, data.accounts.size), style = MaterialTheme.typography.titleMedium)
    Detail(stringResource(R.string.bank_separate))
    // Provider keys are opaque. They must never be shown as if they were the last digits of an IBAN.
    val accountLabels = linkedMapOf<String, String>()
    val counts = remember(data.accounts) { data.accounts.groupingBy { it.bank }.eachCount() }
    val positions = mutableMapOf<String, Int>()
    val balances = remember(data.balances) { data.balances.groupBy { it.account } }
    data.accounts.forEach { account ->
        val number = (positions[account.bank] ?: 0) + 1
        positions[account.bank] = number
        val title = if (counts.getValue(account.bank) > 1)
            stringResource(R.string.bank_numbered, account.bank, number) else account.bank
        accountLabels[account.id] = title
        Panel(highlight = account.id == filter.account) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (balances[account.id].isNullOrEmpty()) Detail(stringResource(R.string.bank_no_balance))
            balances[account.id].orEmpty().forEach { balance ->
                val kind = when (balance.kind) {
                    "ITAV" -> R.string.bank_available
                    "ITBD" -> R.string.bank_booked
                    else -> R.string.bank_other
                }
                Detail(stringResource(kind))
                Text(balance.amount.toPlainString() + " " + balance.currency, style = MaterialTheme.typography.titleLarge)
            }
            Action(if (account.id == filter.account) R.string.bank_all_accounts else R.string.bank_match) {
                update(filter.copy(account = account.id.takeUnless { it == filter.account }, offset = 0))
            }
        }
    }
    Heading(R.string.bank_movements)
    if (filter.account != null) {
        accountLabels[filter.account]?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        Action(R.string.bank_all_accounts) { update(filter.copy(account = null, offset = 0)) }
    }
    var query by remember { mutableStateOf(filter.query) }
    val focus = LocalFocusManager.current
    fun search() {
        focus.clearFocus()
        update(filter.copy(query = query.trim(), offset = 0))
    }
    OutlinedTextField(query, { query = it.take(128) }, modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.bank_search)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }))
    Action(R.string.bank_filter, onClick = ::search)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(null, "BOOK", "PDNG").forEach { status ->
            FilterChip(selected = status == filter.status, onClick = { update(filter.copy(status = status, offset = 0)) },
                label = { Text(if (status == null) stringResource(R.string.bank_all) else statusLabel(status)) })
        }
    }
    if (data.movements.isEmpty()) Detail(stringResource(R.string.bank_empty))
    if (filter.offset > 0) Action(R.string.bank_prev) { update(filter.copy(offset = filter.offset - BANK_PAGE_SIZE)) }
    if (data.movements.isNotEmpty()) Panel {
        data.movements.forEachIndexed { index, movement ->
            if (index > 0) HorizontalDivider()
            Text(movement.description ?: stringResource(R.string.bank_untitled), style = MaterialTheme.typography.titleMedium)
            Text(movement.amount.toPlainString() + " " + movement.currency)
            Detail(listOfNotNull(accountLabels[movement.account], movement.day?.toString(), statusLabel(movement.status)).joinToString(" · "))
        }
    }
    if (data.more) Action(R.string.bank_next) { update(filter.copy(offset = filter.offset + BANK_PAGE_SIZE)) }
}
