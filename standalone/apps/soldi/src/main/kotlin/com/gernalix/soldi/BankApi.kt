package com.gernalix.soldi

import java.io.ByteArrayOutputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal const val MAX_PAGE_BYTES = 2 * 1024 * 1024

internal data class BankResponse(
    val code: Int, val json: String = "", val retryAfter: String? = null, val serverDateMs: Long? = null,
)

/** Only the normalized, read-only mobile interface is used. */
internal sealed class BankQuery(val path: String) {
    data object Accounts : BankQuery("/accounts")
    class Balances(id: String) : BankQuery("/accounts/" + accountKey(id) + "/balances")
    class Movements(id: String, page: Int, history: Boolean) : BankQuery(
        "/accounts/" + accountKey(id) + "/transactions?days=90&page=" +
            page.also { require(it > 0) } + "&page_size=100" + if (history) "&history=1" else ""
    )

    companion object {
        private val safeKey = Regex("[A-Za-z0-9_-]{1,128}")
        fun accountKey(id: String) = id.also { require(safeKey.matches(it)) }
    }
}

internal fun interface BankApi {
    fun get(query: BankQuery, credential: String): BankResponse
}

internal fun validBearer(value: String): Boolean =
    value.length in 1..4096 && value.all { it.code in 33..126 }

internal class ReadOnlyBankApi : BankApi {
    override fun get(query: BankQuery, credential: String): BankResponse {
        val base = BuildConfig.BANK_SERVICE
        check(base.isNotEmpty() && validBearer(credential))
        val root = URI(base)
        val target = URI(base + query.path)
        require(root.scheme == "https" && root.host != null && root.port == -1 && root.userInfo == null &&
            root.rawQuery == null && root.rawFragment == null && root.rawPath.endsWith("/api/v1") &&
            root.host == target.host && root.rawAuthority == target.rawAuthority && target.normalize() == target)
        val connection = target.toURL().openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer " + credential)
            connection.setRequestProperty("User-Agent", "Soldi/1 Android")
            val status = connection.responseCode
            val date = connection.date.takeIf { it > 0 }
            val retry = connection.getHeaderField("Retry-After")
            if (status != 200) return BankResponse(status, retryAfter = retry, serverDateMs = date)
            require(connection.contentLengthLong <= MAX_PAGE_BYTES)
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(bytes.size() + count <= MAX_PAGE_BYTES)
                    bytes.write(buffer, 0, count)
                }
            }
            return BankResponse(status, bytes.toByteArray().decodeToString(throwOnInvalidSequence = true), retry, date)
        } finally {
            connection.disconnect()
        }
    }
}
