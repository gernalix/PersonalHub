package com.gernalix.personalhub.soldi

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes native inference and releases the model after its last in-flight operation. */
internal class FinanceInferenceSession<T : AutoCloseable>(
    private val create: suspend () -> T,
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
    private val mutex = Mutex()
    private val closed = AtomicBoolean()
    private var runtime: T? = null

    suspend fun <R> useRuntime(operation: (T) -> R): R {
        checkOpen()
        return mutex.withLock {
            checkOpen()
            currentCoroutineContext().ensureActive()
            val ready = runtime ?: create().also { runtime = it }
            checkOpen()
            currentCoroutineContext().ensureActive()
            operation(ready).also { checkOpen() }
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw CancellationException("Photo inference session closed")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // The Compose disposal callback may be on the main thread. Keep the
        // native close off it and let an in-flight native call finish first.
        CoroutineScope(cleanupDispatcher).launch {
            mutex.withLock {
                val previous = runtime
                runtime = null
                try {
                    previous?.close()
                } catch (error: Exception) {
                    Log.w("FinanceInference", "Photo model cleanup failed", error)
                }
            }
        }
    }
}
