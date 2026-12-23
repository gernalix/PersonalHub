package com.gernalix.personalhub

import android.content.Context
import com.example.multitimetracker.core.session.DefaultSessionCore
import com.supercontacts.app.data.repository.PeoplePhotoBinding

/** All instrumentation still passes through the original emulator-only safety checks. */
internal class LinkedGalleryAccess(private val context: Context) {
    private val guard = LinkedValuesFixtures(context)
    val db = guard.db
    val sql = guard.sql
    val timer get() = DefaultSessionCore(context)
    suspend fun attachPhoto(id: Long) = PeoplePhotoBinding.attach(db, id)
}
