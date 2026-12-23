package com.gernalix.personalhub.sesso

import dev.formhaus.core.engine.FormEngine
import dev.formhaus.core.engine.FormEngineOptions
import dev.formhaus.core.engine.HiddenValues
import dev.formhaus.core.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.ZoneId

class SessoFormTest {
    private val zone = ZoneId.of("UTC")
    private val start = 1_800_000_012_345L
    private val raw = File("src/main/assets/sesso_form.json").readText()
    private fun engine() = FormEngine(
        SessoForm.definition(raw, SessoCatalog(), null),
        SessoForm.initial(null, start, zone),
        FormEngineOptions(hiddenValues = HiddenValues.CLEAR),
    )

    @Test fun allBranchesAppearOnlyWhenRelevantAndHiddenAnswersAreClearedOnSave() {
        val e = engine()
        val branches = mapOf("anale" to "anal","orale" to "oral","masturbazione" to "manual","gruppo" to "group",
            "cruising" to "cruise","sostanze" to "substances","eiaculazione" to "outcome")
        assertTrue(e.visibleSteps.none { it.id in branches.values })
        for ((flag,step) in branches) {
            e.setValue(flag,JsonValue.Bool(true))
            assertTrue(e.visibleSteps.any { it.id == step })
            e.setValue(flag,JsonValue.Bool(false))
            assertFalse(e.visibleSteps.any { it.id == step })
        }
        e.setValue("anale",JsonValue.Bool(true))
        e.setValue("lube",JsonValue.Bool(false))
        val first = SessoForm.record(e.getSubmitValues(),null,start,zone)
        assertEquals(false,first.lube)
        e.setValue("lube",JsonValue.Bool(true))
        val second = SessoForm.record(e.getSubmitValues(),first,start+1,zone)
        assertEquals(true,second.lube)
        e.setValue("anale",JsonValue.Bool(false))
        val third = SessoForm.record(e.getSubmitValues(),second,start+2,zone)
        assertNull(third.lube)
        assertNull(third.bb)
        assertEquals(first.id,third.id)
        assertEquals(first.created_at,third.created_at)
    }

    @Test fun adapterRejectsStaleHiddenValuesEvenIfSuppliedDirectly() {
        val v = SessoForm.initial(null,start,zone).toMutableStringMap()
        v["anale"]=JsonValue.Bool(false)
        v["lube"]=JsonValue.Bool(true)
        v["orale"]=JsonValue.Bool(false)
        v["io_succhio"]=JsonValue.Bool(true)
        v["eiaculazione"]=JsonValue.Bool(false)
        v["dove_sborra"]=JsonValue.String("fixture")
        val row = SessoForm.record(v,null,start,zone)
        assertNull(row.lube); assertNull(row.io_succhio); assertNull(row.dove_sborra)
    }

    @Test fun editingUnchangedDatesPreservesOriginalMilliseconds() {
        val first = SessoForm.record(SessoForm.initial(null,start,zone),null,start,zone)
            .copy(inizio=start,fine=start+60_001)
        val second = SessoForm.record(SessoForm.initial(first,start,zone),first,start+1,zone)
        assertEquals(first.inizio,second.inizio)
        assertEquals(first.fine,second.fine)
    }

    @Test fun invalidDatesAndUnsafeLinksAreRejected() {
        val v = SessoForm.initial(null,start,zone).toMutableStringMap()
        v["fine"]=JsonValue.String("2000-01-01T00:00")
        assertThrows(IllegalArgumentException::class.java) { SessoForm.record(v,null,start,zone) }
        v.remove("fine")
        v["video"]=JsonValue.String("intent://unsafe")
        assertThrows(IllegalArgumentException::class.java) { SessoForm.record(v,null,start,zone) }
        assertTrue(SessoForm.safeLink("https://example.com/fixture"))
        assertTrue(SessoForm.safeLink("workflowy://example"))
        assertFalse(SessoForm.safeLink("file:///etc/passwd"))
    }
}
