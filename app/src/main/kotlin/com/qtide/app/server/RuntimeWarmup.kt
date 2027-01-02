package com.qtide.app.server

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Runs process-local runtime initialization once. It deliberately does not perform search,
 * resolve, authentication, or media I/O; callers provide only safe module/cache initializers.
 */
class RuntimeWarmup(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "qtide-runtime-warmup").apply { isDaemon = true }
    },
) {
    enum class State { NOT_STARTED, WARMING, READY, FAILED }

    data class Result(val state: State, val elapsedMs: Long, val errorType: String? = null)

    @Volatile
    var state: State = State.NOT_STARTED
        private set

    private var future: Future<Result>? = null
    private var result: Result? = null

    @Synchronized
    fun start(initializers: List<() -> Unit>, nowMs: () -> Long = System::currentTimeMillis): Future<Result> {
        result?.let { return completedFuture(it) }
        future?.let { return it }

        state = State.WARMING
        val started = nowMs()
        future = executor.submit<Result> {
            try {
                initializers.forEach { it() }
                val value = Result(State.READY, nowMs() - started)
                synchronized(this) {
                    if (state != State.FAILED) {
                        state = value.state
                        result = value
                    }
                }
                result ?: value
            } catch (error: Throwable) {
                val value = Result(State.FAILED, nowMs() - started, error.javaClass.simpleName)
                synchronized(this) {
                    if (result == null) {
                        state = value.state
                        result = value
                    }
                }
                result ?: value
            }
        }
        return future!!
    }

    @Synchronized
    fun markTimedOut(timeoutMs: Long): Result {
        future?.cancel(true)
        return result ?: Result(State.FAILED, timeoutMs, "TimeoutException").also {
            state = it.state
            result = it
        }
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun completedFuture(value: Result): Future<Result> = executor.submit<Result> { value }
}
