package com.gernalix.soldi

import com.gernalix.common.storage.EpochMillis
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject

internal data class BankAccount(val id: String, val bank: String, val currencies: List<String>)

internal data class BankBalance(
    val account: String, val kind: String, val amount: BigDecimal, val currency: String,
    val day: LocalDate?, val changedAtMs: Long?,
)

internal data class BankMovement(
    val account: String, val id: String, val amount: BigDecimal, val currency: String,
    val direction: String, val status: String, val day: LocalDate?, val description: String?,
)

internal data class BankReading(
    val fetchedAtMs: Long, val pulledAtMs: Long, val eligibleAtMs: Long?, val history: Boolean,
    val accounts: List<BankAccount>, val balances: List<BankBalance>, val movements: List<BankMovement>,
)

private val currencyCode = Regex("[A-Z]{3}")
private val labelCode = Regex("[A-Z]{4}")
private val knownStatuses = setOf("BOOK", "PDNG", "RJCT", "CNCL", "HOLD", "SCHD", "OTHR")
private val decimal = Regex("-?[0-9]{1,40}(?:[.][0-9]{1,12})?")
private const val MAX_ROWS = 100_000
private const val MAX_BALANCES = 4096
// Bound the complete in-memory snapshot independently of the size limit on a single page.
private const val MAX_RESPONSE_CHARS = 32 * 1024 * 1024

internal fun bankCurrency(s: String) = s.also { require(currencyCode.matches(it)) }
internal fun bankStatus(s: String) = s.also { require(it in knownStatuses) }
internal fun bankKind(s: String) = s.also { require(labelCode.matches(it)) }
internal fun bankAmount(s: String): BigDecimal {
    require(decimal.matches(s))
    return BigDecimal(s).also { require(it.precision() <= 40) }
}
internal fun bankDirection(direction: String, amount: BigDecimal) = direction.also {
    require(it == "CRDT" && amount.signum() >= 0 || it == "DBIT" && amount.signum() <= 0)
}
private fun JSONObject.text(key: String, limit: Int = 256): String =
    (get(key) as String).also { require(it.isNotBlank() && it.length <= limit && '\u0000' !in it) }

private fun JSONObject.optText(key: String, limit: Int = 256): String? =
    if (isNull(key)) null else text(key, limit)

private fun JSONObject.instant(key: String): Long? = optText(key)?.let { EpochMillis.from(Instant.parse(it)) }
private fun JSONObject.integer(key: String): Int = Math.toIntExact(EpochMillis.requireInteger(get(key)))

/** Sequentially read every linked account at a single version. No writes or admin calls.
 * Deadlines are published immediately, even when a later row fails validation. */
internal class BankPull(
    private val now: () -> Long,
    private val get: (BankQuery) -> BankResponse,
    private val hold: (Long) -> Unit,
) {
    private var referenceMs: Long? = null
    private var eligibleMs: Long? = null
    private var requestCount = 0
    private var remainingChars = MAX_RESPONSE_CHARS

    private fun read(query: BankQuery): JSONObject {
        check(++requestCount <= 2_500)
        val reply = get(query)
        val time = now()
        val retry = retryAfterMs(reply.retryAfter, reply.serverDateMs, time)
        if (retry != null) hold(retry)
        when (reply.code) {
            200 -> Unit
            401, 403 -> throw BankFailure(BankResult.RECONNECT)
            429 -> {
                if (retry == null || retry <= time) hold(Math.addExact(time, DAY_MS))
                throw BankFailure(BankResult.LIMITED)
            }
            else -> throw BankFailure(BankResult.UNAVAILABLE)
        }
        if (retry != null && retry > time) throw BankFailure(BankResult.LIMITED)
        remainingChars -= reply.json.length
        require(remainingChars >= 0)
        val root = JSONObject(reply.json)
        val cache = root.getJSONObject("cache")
        val next = cache.instant("next_refresh_eligible_at")?.let { deadline ->
            eligibleMs = maxOf(eligibleMs ?: 0L, deadline)
            serverDeadline(deadline, reply.serverDateMs, time).also(hold)
        }
        if (cache.opt("last_error") == "rate_limited") {
            if (next == null || next <= time) hold(Math.addExact(time, DAY_MS))
            throw BankFailure(BankResult.LIMITED)
        }
        val stamp = cache.instant("fetched_at")
        if (stamp == null || cache.opt("complete") != true || cache.opt("stale") != false ||
            !cache.isNull("last_error") || (referenceMs != null && referenceMs != stamp)) {
            throw BankFailure(BankResult.INCOMPLETE)
        }
        require(stamp in 1..Math.addExact(reply.serverDateMs ?: time, 300_000L))
        referenceMs = stamp
        return root
    }

    private fun JSONObject.rows(name: String, max: Int): List<JSONObject> {
        val array = getJSONArray(name)
        require(array.length() <= max)
        return List(array.length()) { array.getJSONObject(it) }
    }

    fun all(): BankReading {
        check(requestCount == 0)
        val index = read(BankQuery.Accounts)
        val history = index.opt("transaction_history") == true
        val accounts = index.rows("accounts", 512).map { row ->
            val list = row.getJSONArray("currencies")
            require(list.length() <= 128)
            BankAccount(BankQuery.accountKey(row.text("account_id")), row.text("bank"),
                List(list.length()) { bankCurrency(list.get(it) as String) }.distinct())
        }
        require(accounts.distinctBy { it.id }.size == accounts.size)
        val balances = mutableListOf<BankBalance>()
        val movements = mutableListOf<BankMovement>()
        accounts.forEach { account ->
            val id = account.id
            val response = read(BankQuery.Balances(id))
            require(response.text("account_id") == id)
            response.rows("balances", 512).forEach { row ->
                require(balances.size < MAX_BALANCES)
                balances += BankBalance(id, bankKind(row.text("type")), bankAmount(row.text("amount")),
                    bankCurrency(row.text("currency")), row.optText("reference_date")?.let(LocalDate::parse),
                    row.instant("last_changed_at"))
            }
            val seen = hashSetOf<String>()
            var expectedTotal: Int? = null
            var page = 1
            while (true) {
                val root = read(BankQuery.Movements(id, page, history))
                require(root.text("account_id") == id)
                val pages = root.getJSONObject("pagination")
                val total = pages.integer("total")
                require(total in 0..MAX_ROWS && (expectedTotal == null || expectedTotal == total))
                expectedTotal = total
                val size = pages.integer("page_size")
                require(size in 1..100 && pages.integer("page") == page && pages.has("next_page"))
                if (pages.opt("complete") != true) throw BankFailure(BankResult.INCOMPLETE)
                val items = root.rows("transactions", size)
                items.forEach { row ->
                    val key = row.text("transaction_id")
                    require(seen.add(key) && movements.size < MAX_ROWS)
                    val value = bankAmount(row.text("amount"))
                    val date = sequenceOf("booking_date", "transaction_date", "value_date")
                        .mapNotNull { row.optText(it)?.let(LocalDate::parse) }.firstOrNull()
                    movements += BankMovement(id, key, value, bankCurrency(row.text("currency")),
                        bankDirection(row.text("direction"), value), bankStatus(row.text("status")), date,
                        row.optText("description", 4096))
                }
                if (pages.isNull("next_page")) {
                    if (seen.size != total) throw BankFailure(BankResult.INCOMPLETE)
                    break
                }
                require(items.isNotEmpty() && seen.size < total && pages.integer("next_page") == page + 1)
                page++
            }
        }
        return BankReading(checkNotNull(referenceMs), now(), eligibleMs, history, accounts, balances, movements)
    }
}
