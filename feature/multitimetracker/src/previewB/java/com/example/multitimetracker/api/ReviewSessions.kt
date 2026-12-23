package com.example.multitimetracker.api

import android.content.Context
import com.example.multitimetracker.core.session.DefaultSessionCore

/** Present only in the isolated, synthetic review variant. */
class ReviewSessions(context: Context) {
    private val sessions = DefaultSessionCore(context)
    fun insertSession(title: String, start: Long, end: Long?, tags: Set<Long>) =
        sessions.insertSession(title, start, end, tags)
}
