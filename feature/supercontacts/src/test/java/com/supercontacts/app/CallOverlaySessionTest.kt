package com.supercontacts.app

import com.supercontacts.app.CallOverlayPhase.IDLE
import com.supercontacts.app.CallOverlayPhase.OFFHOOK
import com.supercontacts.app.CallOverlayPhase.RINGING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallOverlaySessionTest {
    private val number = "+45 12 34 56 78"

    @Test fun receiverKeepsKnownNumberAcrossBlankDuplicatesAndAnswering() {
        val call = CallOverlaySession()
        assertEquals(CallOverlayUpdate.Show(number), call.update(RINGING, number))
        assertNull(call.update(RINGING, null))
        assertNull(call.update(OFFHOOK, ""))
        assertNull(call.update(OFFHOOK, number))
        assertEquals(CallOverlayUpdate.Hide, call.update(IDLE, null))
        assertNull(call.update(IDLE, number))
    }

    @Test fun ringingWithoutNumberCanBeEnrichedExactlyOnce() {
        val call = CallOverlaySession()
        assertEquals(CallOverlayUpdate.Show(null), call.update(RINGING, " "))
        assertEquals(CallOverlayUpdate.Show(number), call.update(RINGING, number))
        assertNull(call.update(RINGING, number))
    }

    @Test fun nextRingingCallNeverInheritsTheAnsweredCallersNumber() {
        val call = CallOverlaySession()
        call.update(RINGING, number)
        call.update(OFFHOOK, null)
        assertEquals(CallOverlayUpdate.Show(null), call.update(RINGING, null))
        assertEquals(CallOverlayUpdate.Hide, call.update(IDLE, null))
        assertEquals(CallOverlayUpdate.Show(number), call.update(OFFHOOK, number))
    }

    @Test fun manualDismissStaysClosedThroughLateNumberAndAnswer() {
        val call = CallOverlaySession()
        call.update(RINGING, null)
        call.dismiss()
        assertNull(call.update(RINGING, number))
        assertNull(call.update(OFFHOOK, number))
        assertEquals(CallOverlayUpdate.Hide, call.update(IDLE, null))
        assertEquals(CallOverlayUpdate.Show(number), call.update(RINGING, number))
    }
}
