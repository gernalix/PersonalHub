package com.example.multitimetracker.api

import android.content.Context
import com.example.multitimetracker.persistence.SessionRepository
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow

object TimerDataEdits {
    internal val commits = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun editClosedTimesInTransaction(context: Context, id: Long, start: Long, end: Long) =
        SessionRepository(context).editClosedTimesInTransaction(id, start, end)

    fun notifyCommitted() { commits.tryEmit(Unit) }
}
