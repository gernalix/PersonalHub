package com.gernalix.sostanze.widget

import android.util.Log
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.SostanzeRepository
import java.util.UUID
import kotlinx.coroutines.CancellationException

sealed class SubstancesWidgetTapResult {
    data class Recorded(val title: String, val intakeId: Long) : SubstancesWidgetTapResult()
    data object Unavailable : SubstancesWidgetTapResult()
    data object Failed : SubstancesWidgetTapResult()
}

class SubstancesWidgetTapRunner(
    private val repository: SostanzeRepository,
    private val afterSuccessfulWrite: () -> Unit
) {
    suspend fun run(substanceId: Long): SubstancesWidgetTapResult {
        val result = try {
            val tapId = UUID.randomUUID().toString()
            when (val outcome = repository.recordWidgetIntake(substanceId, tapId)) {
                is IntakeOutcome.Recorded -> {
                    // Resolve feedback only from a new read after the outer transaction committed.
                    val title = checkNotNull(repository.widgetIntakeTitle(outcome.id, substanceId, tapId))
                    SubstancesWidgetTapResult.Recorded(title, outcome.id)
                }
                IntakeOutcome.Archived,
                IntakeOutcome.NotFound -> SubstancesWidgetTapResult.Unavailable
                else -> SubstancesWidgetTapResult.Failed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SubstancesWidgetTapResult.Failed
        }
        if (result is SubstancesWidgetTapResult.Recorded) {
            // The intake and stock are committed. Backup scheduling can retry independently.
            try {
                afterSuccessfulWrite()
            } catch (error: Exception) {
                Log.w("SubstancesWidget", "Intake recorded; backup scheduling failed", error)
            }
        }
        return result
    }
}
