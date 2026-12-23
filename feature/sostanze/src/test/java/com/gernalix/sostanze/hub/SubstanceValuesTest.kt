package com.gernalix.sostanze.hub

import org.junit.Assert.*
import org.junit.Test

class SubstanceValuesTest {
    @Test fun flagBitsUseTheSameMondayFirstOrderAsTheRegimen() {
        val fields = scheduledFields("18:00,bad,08:15,08:15",65)
        assertEquals(listOf("08:15","18:00","Monday","Sunday"),fields.map { it.label })
        assertTrue(scheduledFields("",0).isEmpty())
    }

    @Test fun unitIsCaseSensitiveAndStockIsNotADose() {
        assertEquals(unitValue("mg")?.key,unitValue(" mg ")?.key)
        assertNotEquals(unitValue("mg")?.key,unitValue("MG")?.key)
        assertNotEquals(unitValue("mg")?.key,unitValue("mg",true)?.key)
        assertNull(unitValue(" "))
    }

    @Test fun doseRequiresTheSameSubstanceQuantityAndUnit() {
        val medicine = substanceRef("substance", "a")
        val dose = doseValue(medicine, 1.50, "mg")!!
        assertEquals("1.5 mg", dose.label)
        assertEquals(dose.key, doseValue(medicine, 1.5, " mg ")!!.key)
        assertNotEquals(dose.key, doseValue(medicine, 15.0, "mg")!!.key)
        assertNotEquals(dose.key, doseValue(medicine, 1.5, "g")!!.key)
        assertNotEquals(dose.key, doseValue(substanceRef("substance", "b"), 1.5, "mg")!!.key)
        assertNull(doseValue(medicine, 1.5, " "))
        listOf(-1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertNull(doseValue(medicine, it, "mg"))
        }
    }
}
