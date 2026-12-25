package com.mycloner.app.core

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Background work. Calls into the engine are blocking calls to its server process, so they are
 * kept off the main thread and run one after another, in the order they were asked for.
 */
object Tasks {
    private val engine: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "engine-calls")
    }
    private val main = Handler(Looper.getMainLooper())

    /** Runs [work] in the background and hands its outcome to [done] on the main thread. */
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        engine.execute {
            val result = runCatching(work)
            main.post { done(result) }
        }
    }
}
