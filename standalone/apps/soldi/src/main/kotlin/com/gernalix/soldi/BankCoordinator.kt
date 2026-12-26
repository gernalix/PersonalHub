package com.gernalix.soldi

import android.content.Context
import com.gernalix.common.storage.EpochMillis
import com.gernalix.common.storage.ProfileStore
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class BankState(
    val connected: Boolean, val automatic: Boolean, val running: Boolean, val eligibleMs: Long,
    val lastSuccessMs: Long?, val result: BankResult, val data: BankOverview,
)

internal fun interface BankSchedule {
    fun enable(enabled: Boolean)
}

/**
 * Single process, one controller per application. Foreground reads and workers reserve the same budget.
 * A request never holds either lock while waiting for the network.
 */
internal class BankCoordinator(
    context: Context,
    private val profiles: ProfileStore,
    private val access: BankAccess,
    private val api: BankApi,
    private val schedule: BankSchedule,
    private val now: () -> Long = { EpochMillis.now() },
) {
    private val context = context.applicationContext
    private val updates = MutableStateFlow(0L)
    val serviceHost = access.serviceHost
    val version = updates.asStateFlow()
    private var running = false
    private var consent = 0L

    @Synchronized fun reconcile() {
        schedule.enable(access.enabled)
    }

    private fun signal() { updates.value++ }

    @Synchronized fun state(profile: String, scope: String, filter: BankFilter): BankState = synchronized(profiles) {
        check(scope == profiles.serviceScope())
        val same = scope == access.scope
        BankState(same && access.session != null, same && access.enabled, running, access.quota().eligibleMs,
            if (same) access.lastSuccessMs else null, if (same) access.result else BankResult.NEVER,
            profiles.bankOverview(profile, filter))
    }

    @Synchronized fun connect(scope: String, token: String) {
        check(scope == profiles.serviceScope())
        access.connect(scope, token)
        consent++
        signal()
        schedule.enable(false)
    }

    @Synchronized fun disconnect(scope: String) {
        check(scope == profiles.serviceScope() && access.scope == scope)
        invalidate(false)
    }

    private fun invalidate(revoked: Boolean) {
        consent++
        try { access.disconnect(revoked) } finally {
            signal()
            schedule.enable(false)
        }
    }

    @Synchronized fun clear(profile: String, scope: String) = synchronized(profiles) {
        check(scope == profiles.serviceScope())
        check(scope != access.scope || access.session == null)
        profiles.removeBanks(profile, context.getString(R.string.bank_removed_event))
        signal()
    }

    @Synchronized fun automatic(scope: String, value: Boolean) {
        check(scope == profiles.serviceScope() && scope == access.scope && access.session != null)
        if (value == access.enabled) return
        consent++
        access.automatically(value)
        try {
            schedule.enable(value)
        } catch (problem: Exception) {
            if (value) access.automatically(false)
            throw problem
        } finally { signal() }
    }

    fun pull(automatic: Boolean, expectedScope: String? = null, active: () -> Boolean = { true }): BankResult {
        val scope: String
        val profile: String
        val session: String
        val ticket: Long
        val token: String
        synchronized(this) {
            if (running) return BankResult.BUSY
            if (!active()) return BankResult.CANCELLED
            synchronized(profiles) {
                scope = profiles.serviceScope()
                profile = profiles.profiles().active.id
            }
            if (!automatic && scope != expectedScope) return BankResult.CANCELLED
            if (access.scope != scope || (automatic && !access.enabled)) return BankResult.CANCELLED
            session = access.session ?: return BankResult.CANCELLED
            ticket = consent
            val reservation = access.quota().reserve(now()) ?: return BankResult.WAIT
            token = try { access.token() } catch (_: Exception) {
                invalidate(true)
                return BankResult.RECONNECT
            }
            // Commit before the first byte leaves the process. A crash or failure still costs one slot.
            access.save(reservation)
            running = true
            signal()
        }
        fun stillAllowed(): Boolean = active() && access.session == session && access.scope == scope &&
            profiles.serviceScope() == scope && (!automatic || (access.enabled && ticket == consent))
        try {
            val reader = BankPull(now, { query ->
                synchronized(this) { if (!stillAllowed()) throw BankFailure(BankResult.CANCELLED) }
                api.get(query, token)
            }, { deadline ->
                synchronized(this) { access.save(access.quota().defer(deadline)) }
            })
            val reading = reader.all()
            return synchronized(this) {
                synchronized(profiles) {
                    if (!stillAllowed()) return BankResult.CANCELLED
                    val result = profiles.acceptBanks(profile, context.getString(R.string.bank_read_event), reading)
                    access.record(result, reading.pulledAtMs)
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val result = when (failure) {
                is BankFailure -> failure.result
                is IOException -> BankResult.OFFLINE
                else -> BankResult.INVALID
            }
            synchronized(this) {
                if (session == access.session) {
                    if (result == BankResult.RECONNECT) invalidate(true)
                    else if (result != BankResult.CANCELLED) access.record(result)
                }
            }
            return result
        } finally {
            synchronized(this) {
                running = false
                signal()
            }
        }
    }
}
