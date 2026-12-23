package com.gernalix.personalhub

import android.content.Context
import android.content.pm.ApplicationInfo
import com.example.multitimetracker.api.ReviewSessions
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.supercontacts.app.api.ReviewPhotos

internal class LinkedGalleryAccess(private val context: Context) {
    init {
        check(context is PreviewApplication && context.packageName == "com.gernalix.personalhub.previewb")
        check(context.applicationInfo.flags and (ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_ALLOW_BACKUP) == 0)
        check(DatabaseStartupGate.status(context).ready)
    }

    val db = PersonalHubDatabase.get(context)
    val sql = db.openHelper.writableDatabase
    val timer get() = ReviewSessions(context)
    suspend fun attachPhoto(id: Long) = ReviewPhotos.attach(db, id)
}
