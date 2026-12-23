package com.gernalix.personalhub.core.database.capsules.history

import android.content.Context
import androidx.work.Operation
import androidx.work.WorkManager

/** Cancels only the two legacy data-upload jobs. Never schedules work or reads credentials. */
object RetiredGitDataWork {
    fun cancel(context: Context): List<Operation> {
        val manager = WorkManager.getInstance(context.applicationContext)
        return listOf(
            manager.cancelUniqueWork("personalhub-git-data-sync"),
            manager.cancelUniqueWork("personalhub-git-data-recovery"),
        )
    }
}
