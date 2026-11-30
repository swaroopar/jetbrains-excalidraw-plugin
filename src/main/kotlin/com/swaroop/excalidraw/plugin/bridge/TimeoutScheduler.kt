package com.swaroop.excalidraw.plugin.bridge

import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.TimeUnit

/**
 * Schedules [action] after [delayMs]; returns a function that cancels it.
 * Seam so tests can fire bridge request timeouts deterministically.
 */
fun interface TimeoutScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): () -> Unit

    companion object {
        /** Never fires — the default in unit tests that don't exercise timeouts. */
        val NEVER = TimeoutScheduler { _, _ -> {} }

        /** Production: the IDE's shared scheduled executor. */
        fun app(): TimeoutScheduler = TimeoutScheduler { delayMs, action ->
            val future = AppExecutorUtil.getAppScheduledExecutorService()
                .schedule(action, delayMs, TimeUnit.MILLISECONDS)
            return@TimeoutScheduler { future.cancel(false) }
        }
    }
}
