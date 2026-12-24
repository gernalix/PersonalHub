package com.gernalix.sostanze.hub

import android.content.Context
import com.gernalix.sostanze.widget.SubstancesWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SubstancesWidgetsRuntime {
    suspend fun restoreActiveProfile(context: Context) = withContext(Dispatchers.IO) {
        SubstancesWidgetProvider.updateAll(context.applicationContext)
    }
}
