package com.gernalix.personalhub.core.ui

import java.util.Currency
import java.util.Locale

/** Flags are presentation only. Never infer the account's currency from its bank or owner. */
fun hubCurrencyLabel(code: String): String {
    val iso = code.trim().uppercase(Locale.ROOT)
    val territory = when (iso) {
        "EUR" -> "EU"
        "GBP" -> "GB"
        else -> {
            if (iso.length != 3 || iso.any { it !in 'A'..'Z' } || iso.startsWith('X')) return code
            val region = iso.take(2)
            val actual = runCatching { Currency.getInstance(Locale.Builder().setRegion(region).build())?.currencyCode }.getOrNull()
            if (actual != iso) return code
            region
        }
    }
    return buildString { territory.forEach { appendCodePoint(0x1F1E6 + (it - 'A')) } }
}
