package com.gernalix.personalhub.soldi

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionDraft
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import androidx.room.withTransaction
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import java.math.BigDecimal
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal enum class BankingFailure { AUTHORIZATION, RATE_LIMIT, OFFLINE, SERVER, INVALID_RESPONSE }
internal class BankingException(val kind: BankingFailure, cause: Throwable? = null) : Exception(kind.name, cause)
internal data class BankingSyncSummary(val downloaded: Int, val imported: Int, val matched: Int, val pending: Int, val review: Int)
internal fun bankingFailureForHttpStatus(code: Int): BankingFailure = when (code) {
    HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN -> BankingFailure.AUTHORIZATION
    429 -> BankingFailure.RATE_LIMIT
    else -> BankingFailure.SERVER
}

/** Reject non-advancing or runaway pagination instead of repeatedly requesting the same page. */
internal fun checkedBankingNextPage(current: Int, next: Int?): Int {
    if (next == null) return 0
    if (next <= current || next > 10000) throw BankingException(BankingFailure.INVALID_RESPONSE)
    return next
}

internal class BankingRepository(
    context: Context,
    private val fetch: (String, String) -> String = ::fetchBankingJson,
) {
    private val app = context.applicationContext
    private val store = BankingSecureStore(app)
    private val accountRecoveryMutex = Mutex()


    fun configuration(): BankingConfiguration = store.configuration()
    fun cached(): BankingSnapshot? = runCatching(store::readCache).getOrNull()
    fun archivedRecords(): Long = runCatching { BankingRawArchiveStore(app).count() }.getOrDefault(0L)

    /** Upgrade existing archived records with server-provided identities without refreshing the bank. */
    suspend fun backfillArchiveIdentities(): Boolean = withContext(Dispatchers.IO) {
        val archive = BankingRawArchiveStore(app)
        val config = configuration()
        if (!config.configured || archive.cursor().identityIndexed) return@withContext false
        val token = store.readCredential()
        archive.sync { path -> fetch(config.baseUrl + path, token) }
        true
    }

    suspend fun loadArchive(): BankingArchiveData = withContext(Dispatchers.IO) {
        val db = PersonalHubDatabase.get(app)
        val data = projectBankingArchive(BankingRawArchiveStore(app).records(db))
        db.withTransaction {
            check(PersonalHubDatabase.get(app) === db) { "Banking profile changed" }
            val dao = db.financeDao()
            val saved = dao.cards().first()
            val state = store.reconciliationState()
            val existingIds = saved.map { it.id }.toSet()
            val localIds = dao.allAccounts().map { it.id }.toSet()
            data.cards(saved, state).filter { it.id !in existingIds }.forEach { card ->
                dao.putCard(card.copy(accountId = card.accountId?.takeIf { it in localIds }))
            }
        }
        data
    }

    fun configure(baseUrl: String, token: String) = store.saveConfiguration(baseUrl, token)
    fun disconnect() = store.disconnect()
    fun reconciliationState(): BankingReconciliationState =
        store.reconciliationState()

    /**
     * Recreate missing local accounts from already-downloaded provider metadata.
     * Never creates ledger transactions, edits existing accounts or contacts a bank.
     * The stable bank mapping is saved only after the account inserts commit.
     */
    suspend fun restoreLocalAccounts(accounts: List<BankingAccount>): BankingReconciliationState =
        accountRecoveryMutex.withLock {
            withContext(Dispatchers.IO) {
                val database = PersonalHubDatabase.get(app)
                val dao = database.financeDao()
                database.withTransaction {
                    val before = store.reconciliationState()
                    val local = dao.allAccounts()
                    val byId = local.associateBy { it.id }
                    val counts = before.accountLinks.values.groupingBy { it }.eachCount()
                    val safeAccounts = accounts.filter { bank ->
                        val id = before.accountLinks[bank.id]
                        val existing = byId[id]
                        id == null || (counts[id] == 1 && (existing == null || existing.currency in bank.currencies))
                    }
                    val plan = planBankingAccountRecovery(safeAccounts, before, local)
                    plan.missingAccounts.forEach { dao.add(it) }
                    if (plan.accountLinks == before.accountLinks) before else store.updateReconciliationState { latest ->
                        check(latest == before)
                        latest.copy(accountLinks = plan.accountLinks)
                    }
                }
            }
        }

    fun linkAccount(bankAccount: BankingAccount, localAccount: FinanceAccount): BankingReconciliationState {
        require(localAccount.currency in bankAccount.currencies) { "Bank and PersonalHub currencies differ" }
        return store.updateReconciliationState { state ->
            require(state.accountLinks.none { (bankId, localId) ->
                bankId != bankAccount.id && localId == localAccount.id
            }) { "PersonalHub account is already linked" }
            state.copy(accountLinks = state.accountLinks + (bankAccount.id to localAccount.id))
        }
    }

    fun unlinkAccount(bankAccountId: String): BankingReconciliationState = store.updateReconciliationState { state ->
        state.copy(
            accountLinks = state.accountLinks - bankAccountId,
            observedAlerts = state.observedAlerts - bankAccountId,
            notifiedAlerts = state.notifiedAlerts - bankAccountId,
        )
    }

    fun saveAlertPreferences(enabled: Boolean, threshold: BigDecimal): BankingReconciliationState {
        require(!enabled || threshold.signum() > 0) { "Alert threshold must be positive" }
        return store.updateReconciliationState { state ->
            state.copy(
                alertPreferences = BankingAlertPreferences(enabled, threshold.stripTrailingZeros()),
                observedAlerts = if (enabled) state.observedAlerts else emptyMap(),
                notifiedAlerts = if (enabled) state.notifiedAlerts else emptyMap(),
            )
        }
    }

    fun validateSuggestion(
        suggestion: BankingSuggestion,
        draft: TransactionDraft,
        localAccounts: List<FinanceAccount>,
        localRows: List<TransactionView>,
    ): Boolean {
        val snapshot = cached() ?: return false
        return validateBankingSuggestion(suggestion, draft, snapshot, reconciliationState(), localAccounts, localRows)
    }

    fun markSuggestionAccepted(suggestion: BankingSuggestion, transactionUuid: String) {
        store.updateReconciliationState { state ->
            require(transactionUuid !in state.acceptedSuggestions.values && transactionUuid !in state.matchedTransactions.values)
            require(suggestion.key !in state.matchedTransactions)
            require(suggestion.key !in state.acceptedSuggestions) { "Bank suggestion was already accepted" }
            state.copy(acceptedSuggestions = state.acceptedSuggestions + (suggestion.key to transactionUuid))
        }
    }

    suspend fun saveSuggestion(
        suggestion: BankingSuggestion,
        draft: TransactionDraft,
        recurrence: com.gernalix.personalhub.core.database.capsules.soldi.RecurrenceDraft?,
        attachments: List<com.gernalix.personalhub.core.database.capsules.soldi.AttachmentDraft>,
        capsule: com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule,
    ): com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction {
        val db = PersonalHubDatabase.get(app)
        return db.withTransaction {
            val dao = db.financeDao()
            val state = store.reconciliationState()
            val snapshot = requireNotNull(cached())
            val rows = dao.allTransactions().map { TransactionView(it, "", null, null) }
            require(validateBankingSuggestion(suggestion, draft, snapshot, state, dao.allAccounts(), rows))
            val saved = capsule.saveTransactionFromEditor(draft, recurrence, attachments)
            store.updateReconciliationState { current ->
                check(current == state)
                require(suggestion.key !in current.acceptedSuggestions && suggestion.key !in current.matchedTransactions)
                require(saved.uuid !in current.acceptedSuggestions.values && saved.uuid !in current.matchedTransactions.values)
                current.copy(acceptedSuggestions = current.acceptedSuggestions + (suggestion.key to saved.uuid))
            }
            saved
        }
    }

    fun confirmLocalMatch(key: String, uuid: String, accounts: List<FinanceAccount>, rows: List<TransactionView>): BankingReconciliationState =
        store.updateReconciliationState { state ->
            require(key !in state.matchedTransactions && uuid !in state.matchedTransactions.values && uuid !in state.acceptedSuggestions.values)
            val snapshot = requireNotNull(cached())
            val candidates = bankingLocalCandidates(snapshot, state, accounts.associateBy { it.id }, rows)
            require(uuid in candidates[key].orEmpty()) { "Transactions changed. Run the comparison again." }
            val expected = rows.single { it.value.uuid == uuid }.value
            val db = com.gernalix.personalhub.core.database.PersonalHubDatabase.get(app).openHelper.readableDatabase
            db.query("SELECT t.accountId,t.currency,t.amount,t.occurredAt,a.currency FROM finance_transactions t JOIN finance_accounts a ON a.id=t.accountId WHERE t.uuid=?", arrayOf(uuid)).use { live ->
                require(live.moveToFirst() && live.getString(0) == expected.accountId && live.getString(1) == expected.currency &&
                    BigDecimal(live.getString(2)).compareTo(BigDecimal(expected.amount)) == 0 && live.getLong(3) == expected.occurredAt &&
                    live.getString(4) == expected.currency) { "The PersonalHub transaction changed. Run the comparison again." }
            }
            state.copy(matchedTransactions = state.matchedTransactions + (key to uuid))
        }

    fun removeLocalMatch(key: String): BankingReconciliationState = store.updateReconciliationState {
        it.copy(matchedTransactions = it.matchedTransactions - key)
    }

    fun processAlerts(
        snapshot: BankingSnapshot,
        localAccounts: List<FinanceAccount>,
        localRows: List<TransactionView>,
    ): BankingReconciliationState {
        val initial = reconciliationState()
        val result = reconcileBanking(snapshot, initial, localAccounts, localRows)
        val advance = advanceBankingAlerts(initial, result.comparisons)
        var saved = store.updateReconciliationState { current ->
            current.copy(
                observedAlerts = advance.state.observedAlerts,
                notifiedAlerts = advance.state.notifiedAlerts,
            )
        }
        val posted = advance.accountIdsToNotify.filter { BankingAlertNotifier.post(app, it) }
        if (posted.isNotEmpty()) {
            saved = store.updateReconciliationState { current ->
                current.copy(notifiedAlerts = current.notifiedAlerts + posted.mapNotNull { accountId ->
                    current.observedAlerts[accountId]?.let { accountId to it }
                })
            }
        }
        return saved
    }

    /** Room data and bank links are read and written in the same SQLite transaction. */
    suspend fun importRefreshed(snapshot: BankingSnapshot): BankingSyncSummary = withContext(Dispatchers.IO) {
        val db = PersonalHubDatabase.get(app)
        db.withTransaction {
            val dao = db.financeDao()
            val accounts = dao.allAccounts()
            val rows = dao.allTransactions().map { TransactionView(it, "", null, null) }
            var imported = 0
            var matched = 0
            val state = store.reconciliationState()
            val plan = planBankingImport(snapshot, state, accounts, rows)
            var review = plan.review
            val accepted = state.acceptedSuggestions.toMutableMap()
            val matches = state.matchedTransactions.toMutableMap()
            plan.matches.forEach { (key, uuid) -> matches[key] = uuid; matched++ }
            plan.imports.forEach { bank ->
                    val key = "${bank.accountId}:${bank.id}"
                    val uuid = bankingImportUuid(bank.accountId, bank.id)
                    if (dao.transactionByUuid(uuid) != null || uuid in accepted.values || uuid in matches.values) {
                        review++
                    } else {
                        val localId = requireNotNull(state.accountLinks[bank.accountId])
                        val date = requireNotNull(bank.date).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()
                        com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule(db).saveTransaction(
                            TransactionDraft(transactionUuid = uuid, title = requireNotNull(bank.description).trim(),
                                amount = bank.amount.toPlainString(), currency = bank.currency,
                                occurredAt = date.toString(), accountId = localId),
                        )
                        accepted[key] = uuid
                        imported++
                    }
            }
            store.updateReconciliationState { current ->
                check(current == state) { "Bank reconciliation changed during import" }
                current.copy(acceptedSuggestions = accepted, matchedTransactions = matches)
            }
            BankingSyncSummary(snapshot.transactions.size, imported, matched, plan.pending, review)
        }
    }

    suspend fun processAlertsWithFreshData(snapshot: BankingSnapshot): BankingReconciliationState = withContext(Dispatchers.IO) {
        val dao = PersonalHubDatabase.get(app).financeDao()
        processAlerts(snapshot, dao.allAccounts(), dao.allTransactions().map { TransactionView(it, "", null, null) })
    }

    suspend fun refresh(): BankingSnapshot = withContext(Dispatchers.IO) {
        val config = store.configuration()
        if (!config.configured) throw BankingException(BankingFailure.AUTHORIZATION)
        val token = try { store.readCredential() } catch (error: Exception) {
            throw BankingException(BankingFailure.AUTHORIZATION, error)
        }
        try {
            // Advance the raw replica even if the normalized cache is temporarily unavailable.
            BankingRawArchiveStore(app).sync { path -> fetch(config.baseUrl + path, token) }
            val (accounts, accountCache, supportsHistory) = BankingJson.accounts(fetch(config.baseUrl + "/accounts", token))
            val historyFilter = if (supportsHistory) "&history=1" else ""
            val old = store.readCache()
            val balances = mutableListOf<BankingBalance>()
            val transactions = mutableListOf<BankingTransaction>()
            val partial = mutableSetOf<String>()
            var cache = accountCache
            accounts.forEach { account ->
                try {
                    val (accountBalances, balanceCache) = BankingJson.balances(account, fetch(config.baseUrl + "/accounts/${account.id}/balances", token))
                    if (balanceCache.fetchedAt != accountCache.fetchedAt) {
                        throw BankingException(BankingFailure.INVALID_RESPONSE)
                    }
                    val accountTransactions = mutableListOf<BankingTransaction>()
                    cache = strictest(cache, balanceCache)
                    var page = 1
                    do {
                        val (rows, next, transactionCache) = BankingJson.transactions(account,
                            fetch(config.baseUrl + "/accounts/${account.id}/transactions?days=90&page=$page&page_size=100$historyFilter", token))
                        if (transactionCache.fetchedAt != accountCache.fetchedAt) {
                            throw BankingException(BankingFailure.INVALID_RESPONSE)
                        }
                        accountTransactions += rows
                        cache = strictest(cache, transactionCache)
                        page = checkedBankingNextPage(page, next)
                    } while (page > 0)
                    balances += accountBalances
                    transactions += accountTransactions
                } catch (error: BankingException) {
                    if (error.kind == BankingFailure.AUTHORIZATION || error.kind == BankingFailure.RATE_LIMIT) throw error
                    partial += account.id
                    balances += old?.balances.orEmpty().filter { it.accountId == account.id }
                    transactions += old?.transactions.orEmpty().filter { it.accountId == account.id }
                }
            }
            val snapshot = BankingSnapshot(
                accounts = accounts,
                balances = balances,
                transactions = transactions,
                cache = if (partial.isEmpty()) cache else cache.copy(stale = true, complete = false, lastError = "partial"),
                partialAccounts = partial,
            )
            store.saveCache(snapshot)
            snapshot
        } catch (error: BankingException) {
            throw error
        } catch (error: IOException) {
            throw BankingException(BankingFailure.OFFLINE, error)
        } catch (error: Exception) {
            throw BankingException(BankingFailure.INVALID_RESPONSE, error)
        }
    }

    private fun strictest(first: BankingCacheInfo, second: BankingCacheInfo): BankingCacheInfo = BankingCacheInfo(
        fetchedAt = listOfNotNull(first.fetchedAt, second.fetchedAt).minOrNull(),
        ageSeconds = listOfNotNull(first.ageSeconds, second.ageSeconds).maxOrNull(),
        stale = first.stale || second.stale,
        complete = first.complete && second.complete,
        lastError = first.lastError ?: second.lastError,
        nextRefreshEligibleAt = listOfNotNull(first.nextRefreshEligibleAt, second.nextRefreshEligibleAt).maxOrNull(),
    )
}

private fun fetchBankingJson(url: String, token: String): String {
    // Validate before opening a connection, including URLs restored from old preferences.
    BankingSecureStore.requireTrustedRequest(url)
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 20_000
        instanceFollowRedirects = false
        setRequestProperty("Authorization", "Bearer $token")
        setRequestProperty("Accept", "application/json")
        setRequestProperty("User-Agent", "PersonalHub/${BuildConfig.VERSION_NAME} Android")
        useCaches = false
    }
    try {
        return when (val code = connection.responseCode) {
            HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use { it.readText() }
            else -> throw BankingException(bankingFailureForHttpStatus(code), IOException("HTTP $code"))
        }
    } finally { connection.disconnect() }
}
