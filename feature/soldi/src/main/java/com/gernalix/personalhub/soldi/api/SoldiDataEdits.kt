package com.gernalix.personalhub.soldi.api

import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceCapsule

object SoldiDataEdits {
    suspend fun changeLedgerAmount(database: PersonalHubDatabase, uuid: String, amount: String) =
        FinanceCapsule(database).changeLedgerAmount(uuid, amount)
}
