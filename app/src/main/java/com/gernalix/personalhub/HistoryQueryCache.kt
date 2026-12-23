package com.gernalix.personalhub

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retain one completed page and share pending reads independently of a screen's lifetime. */
internal class HistoryQueryCache<K : Any, V : Any>(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val monitor = Any()
    private val serial = Mutex()
    private val pending = mutableMapOf<K, Deferred<V>>()
    private var executing: K? = null
    private var completed: Pair<K, V>? = null
    private var closed = false

    suspend fun load(key: K, loader: suspend () -> V): V {
        currentCoroutineContext().ensureActive()
        val task = synchronized(monitor) {
            if (closed) throw CancellationException("History session closed")
            // Keep the currently executing read (SQLite may not be interruptible), but discard
            // obsolete queued requests before they start. Returning to its key joins that read.
            pending.filter { (k, _) -> k != key && k != executing }.toList().forEach { (k, task) ->
                pending.remove(k)
                task.cancel()
            }
            completed?.takeIf { it.first == key }?.let { return it.second }
            pending[key]?.takeUnless { it.isCompleted } ?: run {
                lateinit var created: Deferred<V>
                created = scope.async(dispatcher, start = CoroutineStart.LAZY) {
                    serial.withLock {
                        synchronized(monitor) { executing = key }
                        try {
                            currentCoroutineContext().ensureActive()
                            val workerContext = currentCoroutineContext()
                            loader().also { value -> synchronized(monitor) {
                                workerContext.ensureActive()
                                completed = key to value
                            } }
                        } finally { synchronized(monitor) { executing = null } }
                    }
                }
                pending[key] = created
                created.invokeOnCompletion { synchronized(monitor) {
                    if (pending[key] === created) pending.remove(key)
                } }
                created
            }
        }
        task.start()
        return task.await()
    }

    fun close() = synchronized(monitor) {
        closed = true
        pending.values.toList().forEach { it.cancel() }
        pending.clear()
        completed = null
    }
}
