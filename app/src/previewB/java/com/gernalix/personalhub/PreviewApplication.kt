package com.gernalix.personalhub

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.work.Configuration
import com.example.multitimetracker.api.TimerStartupApi
import com.gernalix.personalhub.capsules.shortcuts.HubModule
import com.gernalix.personalhub.capsules.shortcuts.LauncherShortcutsCapsule
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.ui.HubModuleDestination
import com.gernalix.personalhub.core.ui.ModuleHistoryUi
import com.gernalix.personalhub.core.ui.ModuleNavigationUi
import com.gernalix.personalhub.shipments.api.ShipmentsRuntime
import com.gernalix.personalhub.soldi.api.SoldiParcelLinks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** Private demo process. No sync, archive listener, restore, export or alert maintenance. */
class PreviewApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration get() = Configuration.Builder().build()
    private val marker by lazy { getSharedPreferences("synthetic-linked-values", Context.MODE_PRIVATE) }

    // One writer, even if Android recreates the launcher during the initial import.
    internal val prepared = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
        try {
            if (!marker.getBoolean("gallery", false)) LinkedGalleryFixtures(this@PreviewApplication).prepare()
            marker.getBoolean("gallery", false)
        } catch (failure: Exception) {
            val location = failure.stackTrace.firstOrNull { it.fileName == "LinkedGalleryFixtures.kt" }
            Log.e("PHReview", "Cannot prepare samples: ${failure.javaClass.simpleName} at ${location?.lineNumber}")
            false
        }
    }

    override fun onCreate() {
        super.onCreate()
        check(packageName == "com.gernalix.personalhub.previewb")
        if (getProcessName() != packageName) return
        TimerStartupApi.applicationOnCreate()
        AlertRuntime.installSources()
        SoldiParcelLinks.install(ShipmentsRuntime::transactionLinks)
        DatabaseStartupGate.startApplicationStartup(this, { DatabaseVault.ensureStartupReady(this) }) {
            initializeHubContextRuntime(this)
            if (marker.getBoolean("gallery", false)) installReviewTags(marker)
            HubActivityFeedback.install(this)
            ModuleNavigationUi.destinations = HubModule.entries.map { module ->
                HubModuleDestination(module.shortcutPath, module.titleRes) { context ->
                    LauncherShortcutsCapsule.moduleIntent(context, module)
                }
            }
            ModuleHistoryUi.screen = { moduleId, onBack ->
                HubHistorySearchScreen(onBack = onBack, scopeModuleId = moduleId)
            }
        }
    }

    internal fun showTags() = installReviewTags(marker)
}

class PreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        val status = TextView(this).apply {
            gravity = Gravity.CENTER
            setText(R.string.review_loading)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        setContentView(status)
        val demo = application as PreviewApplication
        lifecycleScope.launch {
            if (!demo.prepared.await()) {
                status.setText(R.string.review_unavailable)
                return@launch
            }
            demo.showTags()
            startActivity(Intent(this@PreviewActivity, MainActivity::class.java))
            finish()
        }
    }
}
