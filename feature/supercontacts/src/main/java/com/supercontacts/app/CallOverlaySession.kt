package com.supercontacts.app

internal enum class CallOverlayPhase { IDLE, RINGING, OFFHOOK }

internal sealed interface CallOverlayUpdate {
    data class Show(val phoneNumber: String?) : CallOverlayUpdate
    data object Hide : CallOverlayUpdate
}

/** Combines repeated telephony events into one overlay per caller, with optional number enrichment. */
internal class CallOverlaySession {
    private var phase = CallOverlayPhase.IDLE
    private var phoneNumber: String? = null
    private var dismissed = false

    fun update(next: CallOverlayPhase, number: String?): CallOverlayUpdate? {
        if (next == CallOverlayPhase.IDLE) {
            val wasActive = phase != CallOverlayPhase.IDLE
            phase = next
            phoneNumber = null
            dismissed = false
            return if (wasActive) CallOverlayUpdate.Hide else null
        }

        val newCaller = phase == CallOverlayPhase.IDLE ||
            (phase == CallOverlayPhase.OFFHOOK && next == CallOverlayPhase.RINGING)
        if (newCaller) dismissed = false
        val incoming = number?.trim()?.takeIf { it.isNotEmpty() }
        val resolved = incoming ?: phoneNumber.takeUnless { newCaller }
        val changed = newCaller || resolved != phoneNumber
        phase = next
        phoneNumber = resolved
        return if (changed && !dismissed) CallOverlayUpdate.Show(resolved) else null
    }

    fun dismiss() {
        dismissed = true
    }
}
