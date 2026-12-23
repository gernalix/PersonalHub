package com.gernalix.personalhub

import com.gernalix.personalhub.core.database.capsules.backup.BackupFailure

internal fun backupFailureMessage(value: String): Int = when (BackupFailure.fromStored(value)) {
    BackupFailure.SCHEDULING -> R.string.backup_failure_scheduling
    BackupFailure.STARTUP -> R.string.backup_failure_startup
    BackupFailure.RESTART_REQUIRED -> R.string.backup_failure_restart
    BackupFailure.RECOVERY_KEY -> R.string.backup_recipient_required
    BackupFailure.PREPARATION -> R.string.backup_failure_preparation
    BackupFailure.DESTINATION -> R.string.backup_failure_destination
    BackupFailure.PUBLICATION -> R.string.backup_failure_publication
    BackupFailure.RECEIPT -> R.string.backup_failure_receipt
}
