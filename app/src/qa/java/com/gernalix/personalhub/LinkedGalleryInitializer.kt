package com.gernalix.personalhub

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.startup.Initializer
import com.gernalix.personalhub.core.hubcontext.*

/** Only the isolated emulator QA variant has this initializer and the synthetic gallery preferences. */
class LinkedGalleryInitializer : Initializer<Unit> {
    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()

    override fun create(context: Context) {
        if (!context.packageName.matches(Regex("""com\.gernalix\.personalhub\.qa119[0-9]+""")) ||
            Build.HARDWARE !in setOf("goldfish", "ranchu") || !Build.MODEL.contains("sdk", true)) return
        val app = context.applicationContext as Application
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                val marker = app.getSharedPreferences("synthetic-linked-values", Context.MODE_PRIVATE)
                if (!marker.getBoolean("gallery", false)) return
                // Cold launches first create a waiting Activity. DatabaseStartupGate recreates it after
                // HubContextRuntime.initialize has installed the normal sources. Register only then.
                try { HubContextRuntime.adapters() } catch (_: IllegalArgumentException) { return }
                installReviewTags(marker)
                app.unregisterActivityLifecycleCallbacks(this)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
