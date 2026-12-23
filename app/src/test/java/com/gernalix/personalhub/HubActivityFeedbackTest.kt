package com.gernalix.personalhub

import com.gernalix.personalhub.core.database.HubActivityEntity
import com.gernalix.personalhub.core.database.HubActivityStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HubActivityFeedbackTest {
    private fun event(
        origin: String = "user",
        isSystem: Boolean = false,
        status: String = HubActivityStatus.ACTIVE,
        reverts: String? = null,
    ) = HubActivityEntity(
        id = "test",
        occurredAt = 123L,
        moduleId = "places",
        action = "place_created",
        sourceTable = "places",
        origin = origin,
        isSystem = isSystem,
        status = status,
        revertsActivityId = reverts,
    )

    @Test fun onlyForegroundUserMutationsAreEligibleForFeedback() {
        assertTrue(isUserFeedbackCandidate(event()))
        assertFalse(isUserFeedbackCandidate(event(origin = "sync")))
        assertFalse(isUserFeedbackCandidate(event(origin = "automation")))
        assertFalse(isUserFeedbackCandidate(event(isSystem = true)))
    }

    @Test fun historicalUndoRecordsCannotPromptAnotherUndo() {
        assertFalse(isUserFeedbackCandidate(event(status = HubActivityStatus.REVERTED)))
        assertFalse(isUserFeedbackCandidate(event(status = HubActivityStatus.CONFLICT)))
        assertFalse(isUserFeedbackCandidate(event(reverts = "previous-event")))
    }
}
