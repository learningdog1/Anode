package com.nodeseek.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reference-counted single-flight execution isolated from single-caller cancellation.
 *
 * When multiple callers share an in-flight network request, cancelling one caller only decrements
 * the active waiter count and leaves the shared [Deferred] running for the remaining waiters.
 * Once the last waiter cancels, the underlying [Deferred] is cancelled promptly.
 */
internal class SingleFlightExecution<T>(
    scope: CoroutineScope,
    onFinished: (SingleFlightExecution<T>) -> Unit,
    block: suspend () -> Result<T>,
) {
    private val waiters = AtomicInteger(1)

    val deferred: Deferred<Result<T>> = scope.async(start = CoroutineStart.LAZY) {
        block()
    }.also { job ->
        job.invokeOnCompletion {
            onFinished(this@SingleFlightExecution)
        }
    }

    fun tryAddWaiter(): Boolean {
        if (deferred.isCompleted || deferred.isCancelled) return false
        while (true) {
            val current = waiters.get()
            if (current <= 0) return false
            if (waiters.compareAndSet(current, current + 1)) return true
        }
    }

    suspend fun awaitResult(): Result<T> {
        deferred.start()
        return try {
            deferred.await()
        } finally {
            val remaining = waiters.decrementAndGet()
            if (remaining == 0 && !deferred.isCompleted) {
                deferred.cancel(CancellationException("All single-flight waiters cancelled"))
            }
        }
    }
}
