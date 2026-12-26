package com.gernalix.soldi

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class BankingTest {
    private val now = Instant.parse("2026-12-20T08:00:00Z").toEpochMilli()
    private val cache = """"cache":{"fetched_at":"2026-12-20T07:43:00.527Z","stale":false,"complete":true,
        "next_refresh_eligible_at":"2026-12-20T14:00:00Z","last_error":null}"""
    private val index = """{$cache,"accounts":[{"account_id":"a1","bank":"River","currencies":["EUR"]},
        {"account_id":"b2","bank":"Lake","currencies":["DKK"]}],"transaction_history":true}"""
    private fun balances(key: String) = """{$cache,"account_id":"$key","balances":[{
        "type":"ITBD","currency":"EUR","amount":"237.99","reference_date":"2026-12-18",
        "last_changed_at":"2026-12-20T07:40:00.399Z"}]}"""

    private fun page(key: String, n: Int, id: String = "row-$n") =
        """{$cache,"account_id":"$key","transactions":[{"transaction_id":"$id","currency":"EUR",
        "amount":"-0.012345678901","status":"PDNG","direction":"DBIT","booking_date":"2026-12-19"}],
        "pagination":{"page":$n,"page_size":1,"total":2,"complete":true,"next_page":${if (n == 1) "2" else "null"}}}"""

    private fun replies() = mutableListOf(index, balances("a1"), page("a1", 1), page("a1", 2),
        balances("b2"), page("b2", 1), page("b2", 2))

    private val paths = mutableListOf<String>()
    private val holds = mutableListOf<Long>()

    private fun pull(replies: List<String> = replies(), blockAt: Int? = null, code: Int = 429,
        retry: String? = null): BankReading {
        paths.clear()
        holds.clear()
        return BankPull({ now }, { query ->
            paths += query.path
            if (paths.size == blockAt) BankResponse(code, retryAfter = retry)
            else BankResponse(200, replies[paths.lastIndex])
        }, holds::add).all()
    }

    @Test fun rollingLimitCountsFailedAndManualAndAutomaticAttemptsTogether() {
        var quota = BankQuota()
        repeat(4) { i ->
            val t = now + SIX_HOURS_MS * i
            quota = checkNotNull(quota.reserve(t))
            assertNull(quota.reserve(t))
            assertNull(quota.reserve(t + SIX_HOURS_MS - 1))
            assertNull(quota.reserve(now - DAY_MS))
        }
        assertEquals(4, quota.attemptsMs.size)
        assertNull(quota.reserve(now + DAY_MS - 1))
        assertEquals(4, checkNotNull(quota.reserve(now + DAY_MS)).attemptsMs.size)
        val oldBudget = BankQuota(listOf(now, now + 1000, now + 2000, now + 3000))
        assertNull(oldBudget.reserve(now + DAY_MS - 1))
        assertNotNull(oldBudget.reserve(now + DAY_MS))
        val stop = now + 2 * DAY_MS
        val delayed = quota.defer(stop).defer(now + SIX_HOURS_MS)
        assertNull(delayed.reserve(stop - 1))
        assertNotNull(delayed.reserve(stop))
    }

    @Test fun retryAfterHandlesBothFormatsAndClockSkew() {
        assertEquals(now + DAY_MS, retryAfterMs("86400", null, now))
        assertEquals(now + 3600000, retryAfterMs("Sun, 20 Dec 2026 09:00:00 GMT", now, now))
        assertEquals(now + 7200000, retryAfterMs("Sun, 20 Dec 2026 09:00:00 GMT", now - 3600000, now))
        assertNull(retryAfterMs("-5", now, now))
        assertNull(retryAfterMs("bad", now, now))
        assertEquals(Long.MAX_VALUE, retryAfterMs("99999999999999999999999", now, now))
        assertNull(BankQuota().defer(Long.MAX_VALUE).reserve(now))
    }

    @Test fun readsEveryAccountInSequenceAndRetainsMsAndDecimals() {
        val result = pull()
        assertEquals(7, paths.size)
        assertEquals(listOf("/accounts", "/accounts/a1/balances",
            "/accounts/a1/transactions?days=90&page=1&page_size=100&history=1",
            "/accounts/a1/transactions?days=90&page=2&page_size=100&history=1",
            "/accounts/b2/balances", "/accounts/b2/transactions?days=90&page=1&page_size=100&history=1",
            "/accounts/b2/transactions?days=90&page=2&page_size=100&history=1"), paths)
        assertEquals(2, result.accounts.size)
        assertEquals(4, result.movements.size)
        assertEquals("-0.012345678901", result.movements.first().amount.toPlainString())
        assertEquals("2026-12-19", result.movements.first().day.toString())
        assertEquals(527L, result.fetchedAtMs % 1000)
        assertEquals(399L, result.balances.last().changedAtMs!! % 1000)
        assertEquals(now, result.pulledAtMs)
        assertEquals(now + SIX_HOURS_MS, holds.maxOrNull())
    }

    @Test fun noHistoryUnlessAdvertised() {
        val response = replies().also { it[0] = it[0].replace("history\":true", "history\":false") }
        assertFalse(pull(response).history)
        assertTrue(paths.none { it.contains("history") })
    }

    @Test fun limitOnSecondBankStopsAllRequestsWithoutRetryOrPartialResult() {
        assertEquals(BankResult.LIMITED, assertThrows(BankFailure::class.java) {
            pull(blockAt = 5, retry = "172800")
        }.result)
        assertEquals(5, paths.size)
        assertEquals(now + 2 * DAY_MS, holds.maxOrNull())
        assertThrows(BankFailure::class.java) { pull(blockAt = 1) }
        assertEquals(listOf(now + DAY_MS), holds)
        for (code in listOf(401, 403, 503, 301)) {
            val result = assertThrows(BankFailure::class.java) { pull(blockAt = 2, code = code) }.result
            assertEquals(if (code in listOf(401, 403)) BankResult.RECONNECT else BankResult.UNAVAILABLE, result)
            assertEquals(2, paths.size)
        }
    }

    @Test fun rejectsInconsistentCacheMissingCoverageOrRepeatedIds() {
        listOf(
            index.replace("stale\":false", "stale\":true"),
            index.replace("\"last_error\":null", "\"last_error\":\"rate_limited\""),
            index.replace("\"a1\"", "\"b2\""),
            index.replace("a1", "../x"),
        ).forEach { bad ->
            assertThrows(Exception::class.java) { pull(replies().also { it[0] = bad }) }
            assertEquals(1, paths.size)
        }
        val invalid = listOf(page("a1", 1), page("a1", 2, "row-1"), page("wrong", 2),
            page("a1", 2).replace("07:43:00", "07:43:01"),
            page("a1", 2).replace("DBIT", "CRDT"), page("a1", 2).replace("total\":2", "total\":3"),
            page("a1", 2).replace("complete\":true", "complete\":false"))
        for (reply in invalid) {
            assertThrows(Exception::class.java) { pull(replies().also { it[3] = reply }) }
            assertEquals(4, paths.size)
        }
    }

    @Test fun blocksEarlyPaginationTerminationOrCyclesOrNonIntegerFields() {
        for (next in listOf("1", "3", "2.0", "null", "\"2\"")) {
            val changed = page("a1", 1).replace("next_page\":2", "next_page\":" + next)
            assertThrows(Exception::class.java) { pull(replies().also { it[2] = changed }) }
            assertEquals(3, paths.size)
        }
    }

    @Test fun invalidOrExpiredRateLimitHintsFallBackToAFullDay() {
        for (retry in listOf("0", "Sun, 20 Dec 2026 07:00:00 GMT", "invalid")) {
            assertEquals(BankResult.LIMITED, assertThrows(BankFailure::class.java) {
                pull(blockAt = 1, code = 429, retry = retry)
            }.result)
            assertEquals(1, paths.size)
            assertEquals(now + DAY_MS, holds.maxOrNull())
        }
        val payload = index.replace("\"last_error\":null", "\"last_error\":\"rate_limited\"")
            .replace("T14:00:00Z", "T06:00:00Z")
        assertEquals(BankResult.LIMITED, assertThrows(BankFailure::class.java) { pull(listOf(payload)) }.result)
        assertEquals(now + DAY_MS, holds.maxOrNull())
        assertEquals(1, paths.size)
    }

    @Test fun laterAccountCanExtendButCannotShortenTheHoldEvenWhenItFails() {
        val pages = replies().also {
            it[4] = it[4].replace("2026-12-20T14:00", "2026-12-22T14:00")
            it[6] = it[6].replace("DBIT", "CRDT")
        }
        var quota = checkNotNull(BankQuota().reserve(now))
        val reader = BankPull({ now }, {
            paths += it.path
            BankResponse(200, pages[paths.lastIndex], serverDateMs = now)
        }, { quota = quota.defer(it) })
        assertThrows(IllegalArgumentException::class.java) { reader.all() }
        val end = now + DAY_MS * 2 + SIX_HOURS_MS
        assertEquals(end, quota.eligibleMs)
        assertNull(quota.reserve(end - 1))
        assertNotNull(quota.reserve(end))
    }

    @Test fun allowedRoutesAndInputOnly() {
        for (id in listOf("", "abc?", "//host", "..", "a#b", "u%2F")) {
            assertThrows(IllegalArgumentException::class.java) { BankQuery.Balances(id) }
        }
        assertFalse(validBearer("a\rb"))
        assertFalse(validBearer("test token"))
        assertFalse(validBearer(""))
        assertTrue(validBearer("test-only-example"))
        assertEquals("", BuildConfig.BANK_SERVICE)
        assertThrows(IllegalStateException::class.java) {
            ReadOnlyBankApi().get(BankQuery.Accounts, "example")
        }
    }
}
