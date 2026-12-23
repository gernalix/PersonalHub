package com.gernalix.personalhub.notifications.api

import android.content.Context
import android.net.Uri
import com.gernalix.personalhub.core.database.AuxiliaryDatabaseRestore
import com.gernalix.personalhub.core.database.HubAutoExport
import com.gernalix.personalhub.notifications.capsules.archive.ArchiveStore
import com.gernalix.personalhub.notifications.capsules.archive.CollectorContinuity
import java.io.File

/** Keeps the pre-existing local notification archive in the user's configured SAF backup. */
object NotificationsArchiveBackup : AuxiliaryDatabaseRestore {
    override val fileName = "notifications.sqlite"

    override fun revision(context: Context): Long = ArchiveStore.get(context).backupRevision()

    override fun snapshot(context: Context, target: File): Long =
        ArchiveStore.get(context).backupSnapshot(target)

    override fun validateRestore(context: Context, snapshot: File) =
        ArchiveStore.get(context).validateRestoreSnapshot(snapshot)

    override fun restoreSnapshot(context: Context, snapshot: File) {
        snapshot.inputStream().use { ArchiveStore.get(context).restoreSnapshot(it) }
    }

    override fun <T> withRestoreLock(context: Context, block: () -> T): T =
        ArchiveStore.get(context).withRestoreLock(block)

    fun restore(context: Context, uri: Uri) {
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            ArchiveStore.get(context).restoreSnapshot(input)
        }
        // Only the standalone import reconciles now. Coordinated bundle restore must
        // finish all owners and restart before any runtime reads the new archive.
        CollectorContinuity.applyCurrentChoice(context)
        runCatching { HubAutoExport.requestCoalesced(context) }
    }

    fun install() = HubAutoExport.registerAuxiliary(this)
}
