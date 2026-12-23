package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.ui.hubCurrencyLabel

internal fun currencyLabel(code: String): String = hubCurrencyLabel(code)

internal fun currencyFacet(iso: String): SoldiFacet? =
    iso.takeIf { it.isNotBlank() && it != "null" }?.let {
        SoldiFacet(SoldiFacetKey(SoldiFacetKind.CURRENCY, it), currencyLabel(it))
    }

internal fun FinanceAccount.accountLabel() = accountLabel(name, currency)

internal fun accountLabel(name: String, currency: String): String {
    val label = name.trim()
    if (currency.isBlank() || currency == "null") return label
    val badge = currencyLabel(currency)
    if (label.endsWith(badge) && badge != currency) return label
    val stem = sequenceOf(" ($currency)", " · $currency", " - $currency", " $currency", "($currency)").firstOrNull {
        label.endsWith(it, ignoreCase = true)
    }?.let { label.dropLast(it.length).trimEnd() } ?: label
    if (stem.equals(currency, ignoreCase = true)) return badge
    return "$stem $badge".trim()
}
