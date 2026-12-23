package com.gernalix.personalhub.core.alerts

import android.content.Context
import android.content.Intent
import android.net.Uri

/** Internal entry point for the standalone PersonalHub alert center. */
object UnifiedAlertsRoute {
    private const val ACTION_OPEN_ALERTS = "com.example.multitimetracker.action.OPEN_ALERTS"

    enum class Filter { ALL, TIMER, PLACES, SOLDI, SHIPMENTS, SUBSTANCES }

    data class Request(val filter: Filter, val placeId: String? = null)

    fun intent(context: Context, filter: Filter = Filter.ALL, placeId: String? = null): Intent {
        val uri = Uri.Builder().scheme("personalhub").authority("module").path("/alerts")
            .appendQueryParameter("alerts", filter.name.lowercase())
        if (placeId != null) uri.appendQueryParameter("placeId", placeId)
        return Intent(ACTION_OPEN_ALERTS, uri.build()).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    fun parse(intent: Intent?): Request? {
        val uri = intent?.data ?: return null
        if (uri.scheme != "personalhub" || uri.host != "module") return null
        if (uri.path != "/alerts" && uri.path != "/timer") return null
        val filter = when (uri.getQueryParameter("alerts")) {
            "all" -> Filter.ALL
            "timer" -> Filter.TIMER
            "places" -> Filter.PLACES
            "soldi" -> Filter.SOLDI
            "shipments" -> Filter.SHIPMENTS
            "substances" -> Filter.SUBSTANCES
            else -> return null
        }
        return Request(filter, uri.getQueryParameter("placeId")?.takeIf(String::isNotBlank))
    }
}
