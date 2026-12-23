package com.gernalix.personalhub.soldi.api

import android.content.Context
import android.content.Intent

/** Application-provided read-only backlinks for a transaction and its line items. */
object SoldiParcelLinks {
    @Volatile private var resolver: ((Context, String) -> List<Pair<String, Intent>>)? = null

    fun install(resolve: (Context, String) -> List<Pair<String, Intent>>) {
        resolver = resolve
    }

    internal fun forTransaction(context: Context, transactionUuid: String) =
        resolver?.invoke(context, transactionUuid).orEmpty()
}
