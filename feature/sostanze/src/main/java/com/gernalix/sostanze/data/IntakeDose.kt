package com.gernalix.sostanze.data

import java.math.MathContext

/** Older receipts can represent several units. Only the total belongs in a dose field. */
internal fun intakeAmount(dose: Double, quantity: Double): Double {
    if (!dose.isFinite() || !quantity.isFinite() || dose <= 0.0 || quantity <= 0.0) return Double.NaN
    if (quantity == 1.0) return dose
    return (dose.toBigDecimal() * quantity.toBigDecimal()).toDouble()
}

internal val IntakeEventEntity.totalDose: Double get() = intakeAmount(dose, quantity)

internal fun IntakeEventEntity.perUnitDose(total: Double): Double? {
    if (!total.isFinite() || total <= 0.0 || !quantity.isFinite() || quantity <= 0.0) return null
    if (total == totalDose) return dose
    if (quantity == 1.0) return total
    // An edit does not change the historical number of scheduled doses or prescription units.
    return total.toBigDecimal().divide(quantity.toBigDecimal(), MathContext.DECIMAL128).toDouble()
        .takeIf { it.isFinite() && it > 0.0 }
}

internal fun Double.doseNumber(): String =
    if (isFinite()) toBigDecimal().stripTrailingZeros().toPlainString() else ""

internal fun doseLabel(dose: Double, quantity: Double, unit: String): String =
    intakeAmount(dose, quantity).doseNumber().let { if (it.isEmpty()) "—" else "$it $unit" }

internal val IntakeEventEntity.doseLabel: String get() = doseLabel(dose, quantity, doseUnit)
