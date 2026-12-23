package com.gernalix.personalhub

import com.gernalix.personalhub.core.database.capsules.history.HistoryAttribute
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])
class HistoryDetailsTest {
    @Test fun beforeAfterKeepTheirFieldWithoutSurfacingPricesOrPrivatePayloads() {
        val fields = changedValues("people","semantic","person",
            """{"company":"Studio","name":"Alex","notes":"private","amount":42,"other_id":1}""",
            """{"company":"Print","name":"Alex","notes":"hidden","amount":24,"other_id":2}""")
        fun labels(property: HistoryAttribute.Kind) = fields.filter {
            it.selection.filter.attribute?.property == property
        }.map { it.selection.label }
        assertEquals(listOf("Studio"),labels(HistoryAttribute.Kind.BEFORE))
        assertEquals(listOf("Print"),labels(HistoryAttribute.Kind.AFTER))
        assertFalse(fields.any { it.selection.label == "Alex" || it.selection.filter.attribute?.column == "other_id" })
        assertTrue(fields.filter { it.selection.filter.attribute?.property != HistoryAttribute.Kind.FIELD }.all { it.repeatedOnly })
        assertTrue(changedValues("people","activity","contacts",null,"broken").isEmpty())
    }
}
