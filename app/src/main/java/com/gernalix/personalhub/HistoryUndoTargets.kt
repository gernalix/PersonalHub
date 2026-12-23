package com.gernalix.personalhub

import androidx.sqlite.db.SupportSQLiteDatabase
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoResolver
import com.gernalix.personalhub.core.database.capsules.mutationevents.MutationUndoTarget
import com.gernalix.sostanze.hub.SubstancesHistoryUndo
import com.example.multitimetracker.hub.TimerHistoryUndo

/** Composition root routes domain-owned inverses; core/database never imports a feature. */
internal fun resolveHistoryUndoTarget(db: SupportSQLiteDatabase, transaction: String): MutationUndoTarget? =
    if (SubstancesHistoryUndo.available(db, transaction)) MutationUndoTarget.Intakes(transaction)
    else if (TimerHistoryUndo.available(db, transaction)) MutationUndoTarget.Timer(transaction)
    else MutationUndoResolver.resolve(db, transaction)
