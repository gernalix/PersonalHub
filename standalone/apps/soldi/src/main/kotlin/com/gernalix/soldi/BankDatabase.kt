package com.gernalix.soldi

import android.database.sqlite.SQLiteDatabase
import com.gernalix.common.storage.ProductSchema
import com.gernalix.common.storage.ProfileStore
import java.time.LocalDate

/** Consent, credentials, endpoints, worker state and attempt budget are never in this database. */
internal object SoldiSchema : ProductSchema {
    override val version = 1

    override fun create(database: SQLiteDatabase) = with(database) {
        execSQL("""CREATE TABLE bank_reading(
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            fetched_at_ms INTEGER NOT NULL CHECK(fetched_at_ms>0),
            pulled_at_ms INTEGER NOT NULL CHECK(pulled_at_ms>0),
            eligible_at_ms INTEGER, has_history INTEGER NOT NULL CHECK(has_history IN (0,1)))""")
        execSQL("""CREATE TABLE bank_account(
            id TEXT NOT NULL PRIMARY KEY CHECK(length(id) BETWEEN 1 AND 128),
            bank TEXT NOT NULL CHECK(length(bank) BETWEEN 1 AND 256),
            currencies TEXT NOT NULL CHECK(length(currencies)<=512))""")
        execSQL("""CREATE TABLE bank_balance(
            account TEXT NOT NULL REFERENCES bank_account(id) ON DELETE CASCADE,
            kind TEXT NOT NULL CHECK(length(kind)=4), amount TEXT NOT NULL CHECK(length(amount)<=54),
            currency TEXT NOT NULL CHECK(length(currency)=3), reference_day TEXT, changed_at_ms INTEGER)""")
        execSQL("""CREATE TABLE bank_movement(
            account TEXT NOT NULL REFERENCES bank_account(id) ON DELETE CASCADE,
            id TEXT NOT NULL CHECK(length(id) BETWEEN 1 AND 256),
            amount TEXT NOT NULL CHECK(length(amount)<=54), currency TEXT NOT NULL CHECK(length(currency)=3),
            direction TEXT NOT NULL CHECK(direction IN ('CRDT','DBIT')),
            status TEXT NOT NULL CHECK(length(status)=4), booking_day TEXT,
            description TEXT CHECK(length(description)<=4096),
            PRIMARY KEY(account,id))""")
        execSQL("CREATE INDEX bank_movement_date ON bank_movement(booking_day DESC,account,id)")
        execSQL("CREATE INDEX bank_balance_account ON bank_balance(account)")
    }

    override fun validate(database: SQLiteDatabase) = with(database) {
        val hasReading = rawQuery("SELECT 1 FROM bank_reading", null).use { it.moveToFirst() }
        rawQuery("SELECT id, bank, currencies FROM bank_account", null).use {
            require(it.count <= 512 && (hasReading || it.count == 0))
            while (it.moveToNext()) {
                BankQuery.accountKey(it.getString(0))
                require(it.getString(1).isNotBlank())
                if (it.getString(2).isNotEmpty()) it.getString(2).split(",").forEach(::bankCurrency)
            }
        }
        rawQuery("SELECT kind,amount,currency,reference_day FROM bank_balance", null).use {
            require(it.count <= 4096)
            while (it.moveToNext()) {
                bankKind(it.getString(0))
                bankAmount(it.getString(1))
                bankCurrency(it.getString(2))
                it.getString(3)?.let(LocalDate::parse)
            }
        }
        rawQuery("SELECT id,amount,currency,direction,status,booking_day FROM bank_movement", null).use {
            require(it.count <= 100_000)
            while (it.moveToNext()) {
                require(it.getString(0).isNotBlank())
                bankDirection(it.getString(3), bankAmount(it.getString(1)))
                bankCurrency(it.getString(2))
                bankStatus(it.getString(4))
                it.getString(5)?.let(LocalDate::parse)
            }
        }
        Unit
    }
}

internal data class BankFilter(
    val query: String = "", val account: String? = null, val status: String? = null, val offset: Int = 0,
)

internal data class BankOverview(
    val fetchedAtMs: Long?, val pulledAtMs: Long?, val accounts: List<BankAccount>,
    val balances: List<BankBalance>, val movements: List<BankMovement>, val more: Boolean,
)

internal const val BANK_PAGE_SIZE = 50

private fun SQLiteDatabase.clearBanks() {
    execSQL("DELETE FROM bank_account")
    execSQL("DELETE FROM bank_reading")
}

internal fun ProfileStore.removeBanks(profile: String, description: String) {
    change(profile, description) { clearBanks() }
}

/** Replace the snapshot only after all banks and all their pages have passed validation. */
internal fun ProfileStore.acceptBanks(profile: String, description: String, reading: BankReading): BankResult =
    synchronized(this) {
        val previous = read(profile) {
            rawQuery("SELECT fetched_at_ms FROM bank_reading", null).use { if (it.moveToFirst()) it.getLong(0) else null }
        }
        if (previous != null) {
            if (previous > reading.fetchedAtMs) throw BankFailure(BankResult.INCOMPLETE)
            if (previous == reading.fetchedAtMs) return@synchronized BankResult.UNCHANGED
            // A transient empty account index must not erase the user's last useful offline snapshot.
            if (reading.accounts.isEmpty() && read(profile) {
                    rawQuery("SELECT 1 FROM bank_account LIMIT 1", null).use { it.moveToFirst() }
                }) throw BankFailure(BankResult.INCOMPLETE)
        }
        change(profile, description) {
            clearBanks()
            execSQL("INSERT INTO bank_reading VALUES (1,?,?,?,?)", arrayOf<Any?>(reading.fetchedAtMs,
                reading.pulledAtMs, reading.eligibleAtMs, if (reading.history) 1 else 0))
            reading.accounts.forEach {
                execSQL("INSERT INTO bank_account VALUES (?,?,?)", arrayOf(it.id, it.bank, it.currencies.joinToString(",")))
            }
            reading.balances.forEach {
                execSQL("INSERT INTO bank_balance VALUES (?,?,?,?,?,?)", arrayOf<Any?>(it.account, it.kind,
                    it.amount.toPlainString(), it.currency, it.day?.toString(), it.changedAtMs))
            }
            reading.movements.forEach {
                execSQL("INSERT INTO bank_movement VALUES (?,?,?,?,?,?,?,?)", arrayOf<Any?>(it.account, it.id,
                    it.amount.toPlainString(), it.currency, it.direction, it.status, it.day?.toString(), it.description))
            }
        }
        BankResult.SAVED
    }

internal fun ProfileStore.bankOverview(profile: String, filter: BankFilter): BankOverview = read(profile) {
    val stamps = rawQuery("SELECT fetched_at_ms,pulled_at_ms FROM bank_reading", null).use {
        if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
    }
    val accounts = rawQuery("SELECT id,bank,currencies FROM bank_account ORDER BY bank, id", null).use {
        buildList {
            while (it.moveToNext()) add(BankAccount(it.getString(0), it.getString(1),
                it.getString(2).split(",").filter(String::isNotEmpty)))
        }
    }
    val balances = rawQuery("SELECT account,kind,amount,currency,reference_day,changed_at_ms FROM bank_balance ORDER BY account,currency,kind", null).use {
        buildList {
            while (it.moveToNext()) add(BankBalance(it.getString(0), it.getString(1), bankAmount(it.getString(2)),
                it.getString(3), it.getString(4)?.let(LocalDate::parse), if (it.isNull(5)) null else it.getLong(5)))
        }
    }
    val terms = mutableListOf("1")
    val args = mutableListOf<String>()
    filter.query.trim().takeIf(String::isNotEmpty)?.let {
        terms += "instr(lower(coalesce(description,'') || ' ' || bank || ' ' || currency || ' ' || amount),lower(?))>0"
        args += it
    }
    filter.account?.let { terms += "account=?"; args += it }
    filter.status?.let { terms += "status=?"; args += it }
    require(filter.offset >= 0)
    args += filter.offset.toString()
    val sql = """SELECT m.account,m.id,m.amount,m.currency,m.direction,m.status,m.booking_day,m.description
        FROM bank_movement m JOIN bank_account a ON a.id=m.account
        WHERE """ + terms.joinToString(" AND ") +
        " ORDER BY m.booking_day DESC,m.account,m.id LIMIT " + (BANK_PAGE_SIZE + 1) + " OFFSET ?"
    val movements = rawQuery(sql, args.toTypedArray()).use {
        buildList {
            while (it.moveToNext()) add(BankMovement(it.getString(0), it.getString(1), bankAmount(it.getString(2)),
                it.getString(3), it.getString(4), it.getString(5), it.getString(6)?.let(LocalDate::parse), it.getString(7)))
        }
    }
    BankOverview(stamps?.first, stamps?.second, accounts, balances, movements.take(BANK_PAGE_SIZE), movements.size > BANK_PAGE_SIZE)
}
