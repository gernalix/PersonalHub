package com.gernalix.personalhub.capsules.settings

import com.gernalix.personalhub.R
import com.gernalix.personalhub.core.database.DatabaseImportRequiresRestart
import com.gernalix.personalhub.core.database.DatabaseReplacementPending
import com.gernalix.personalhub.core.database.ImportRolledBack
import com.gernalix.personalhub.core.database.ProfileSwitchRequiresRestart
import com.gernalix.personalhub.core.database.capsules.backup.BundleRestoreRequiresRestart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val databaseTransitions = Mutex()

internal enum class ProfileRestartReason(val messageRes: Int) {
    CHANGED(R.string.database_profile_changed_restart),
    ROLLED_BACK(R.string.database_profile_rollback_restart),
    RECOVERY_PENDING(R.string.database_recovery_restart),
}

internal enum class DatabaseRestoreRestartReason(val messageRes: Int) {
    IMPORTED(R.string.database_imported),
    ROLLED_BACK(R.string.database_rolled_back),
    RECOVERY_PENDING(R.string.database_recovery_restart),
}

internal fun profileRestartReason(error: Throwable): ProfileRestartReason? = when (error) {
    is ImportRolledBack -> ProfileRestartReason.ROLLED_BACK
    is DatabaseReplacementPending -> ProfileRestartReason.RECOVERY_PENDING
    is ProfileSwitchRequiresRestart ->
        if (error.committed) ProfileRestartReason.CHANGED else ProfileRestartReason.RECOVERY_PENDING
    else -> null
}

/** Finish both the profile transition and its restart on the worker that mounted the database. */
internal suspend fun switchDatabaseProfileAndRestart(
    switch: suspend () -> Boolean,
    restart: (ProfileRestartReason) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) = withContext(NonCancellable + dispatcher) {
    databaseTransitions.withLock {
        val reason = try {
            if (!switch()) return@withLock
            ProfileRestartReason.CHANGED
        } catch (error: Exception) {
            profileRestartReason(error) ?: throw error
        }
        restart(reason)
    }
}

/** Once accepted, reach recovery/restart even if the Activity disappears. Restart must
 * use application context and run on the worker: the old UI may wait on a frozen DB. */
internal suspend fun databaseRestoreAndRestart(
    retire: suspend () -> Unit,
    replace: suspend () -> Unit,
    resumePrevious: suspend () -> Unit,
    restart: (DatabaseRestoreRestartReason) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) = withContext(NonCancellable + dispatcher) {
    databaseTransitions.withLock {
        val reason = try {
            retire()
            replace()
            DatabaseRestoreRestartReason.IMPORTED
        } catch (_: DatabaseReplacementPending) {
            DatabaseRestoreRestartReason.RECOVERY_PENDING
        } catch (_: BundleRestoreRequiresRestart) {
            DatabaseRestoreRestartReason.IMPORTED
        } catch (error: DatabaseImportRequiresRestart) {
            if (error.committed) DatabaseRestoreRestartReason.IMPORTED else DatabaseRestoreRestartReason.RECOVERY_PENDING
        } catch (_: ImportRolledBack) {
            DatabaseRestoreRestartReason.ROLLED_BACK
        } catch (error: Exception) {
            try { resumePrevious() } catch (resumeError: Exception) {
                if (resumeError !== error) error.addSuppressed(resumeError)
            }
            throw error
        }
        // The caller UI may be gone or waiting on the frozen database.
        restart(reason)
    }
}
