package com.gernalix.personalhub.soldi.api

import android.content.Context
import org.json.JSONObject
import java.time.Instant

/** Optional application integration over the existing full-message Gmail fetch. */
object GmailParcelFeed {
    @Volatile private var factory: ((Context, String, String) -> GmailParcelBatch)? = null

    fun install(begin: (context: Context, profile: String, account: String) -> GmailParcelBatch) {
        factory = begin
    }

    internal fun begin(context: Context, profile: String, account: String) = factory?.invoke(context, profile, account)
}

interface GmailParcelBatch {
    val sourceRevision: String
    val senderDomains: Set<String>
    fun accept(id: String, from: String, subject: String, plain: String, authenticatedDomain: String?, received: Instant, parcel: JSONObject?)
    fun commit(unavailableIds: Set<String>)
    fun afterCommit()
}
