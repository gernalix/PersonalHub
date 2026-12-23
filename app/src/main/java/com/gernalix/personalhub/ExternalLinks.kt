package com.gernalix.personalhub

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri

internal fun Context.openHttpsLink(url: String, allowedHost: String, newTask: Boolean = false): Boolean {
    val uri = url.toUri()
    if (uri.scheme != "https" || uri.host != allowedHost || uri.userInfo != null) return false

    val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    val handler = packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
    val launch = if (handler != null && handler.exported &&
        handler.packageName != "android" && handler.packageName != packageName
    ) {
        view.setClassName(handler.packageName, handler.name)
    } else {
        Intent.createChooser(view, null)
    }
    if (newTask) launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        startActivity(launch)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
