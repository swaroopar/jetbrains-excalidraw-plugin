package com.swaroop.excalidraw.plugin.bridge

import com.intellij.openapi.application.ApplicationManager
import com.swaroop.excalidraw.plugin.util.runOnEdtOrNow


/**
 * A callback slot that fires at most once with the next value handed to [deliver],
 * on the EDT (falling back to a direct call outside a live [ApplicationManager]
 * context, e.g. unit tests).
 *
 * Replaces three hand-written copies of "store-once/clear/deliver-on-EDT" that
 * previously lived on [ExcalidrawJsBridge] as separate `@Volatile` fields
 * ([ExcalidrawJsBridge.registerExportResultCallback]/[ExcalidrawJsBridge.registerPngExtractedCallback]/
 * [ExcalidrawJsBridge.registerPngExportedCallback]) with near-identical dispatch code.
 *
 * Volatile so that a [set] from one thread (the registering caller) and a [deliver]
 * from another (the JCEF message-router thread) observe a consistent slot.
 */
internal class OneShotCallback<T> {

    @Volatile
    private var callback: ((T) -> Unit)? = null

    /** Stores [cb] to be delivered at most once by the next [deliver] call. */
    fun set(cb: (T) -> Unit) {
        callback = cb
    }

    /**
     * If a callback is registered, clears the slot and invokes it with [value] exactly
     * once via [runOnEdtOrNow]. A no-op if no callback is registered.
     */
    fun deliver(value: T) {
        val cb = callback ?: return
        callback = null
        runOnEdtOrNow { cb(value) }
    }

    /** Clears the slot without delivering, so a pending callback never fires. */
    fun clear() {
        callback = null
    }
}

/**
 * Pairs asynchronous JS requests with their results: at most one request is in flight;
 * later ones wait in FIFO order. Each request gets an id that the page echoes back in
 * its result. If the page does not answer within the timeout (renderer crash, page
 * reload), the request completes with [timedOut] and the next one starts, so a lost
 * answer can never block later requests. A result whose id does not match the request
 * in flight (a late answer to a timed-out request) is dropped instead of being handed
 * to the wrong caller (specs/tla/PngAutosave.tla, specs/tla/ExportSlot.tla).
 *
 * Results are delivered on the EDT via [runOnEdtOrNow].
 */
internal class SerialRequestChannel<T>(
    private val timeouts: TimeoutScheduler,
    private val timeoutMs: Long,
    private val timedOut: () -> T
) {
    private class InFlight<T>(val id: Long, val cb: (T) -> Unit, var cancelTimeout: () -> Unit = {})

    private val lock = Any()
    private var nextId = 1L
    private var inFlight: InFlight<T>? = null
    private val waiting = ArrayDeque<Pair<(T) -> Unit, (Long) -> Unit>>()

    /** Sends now if idle, otherwise queues [send] until earlier requests complete. */
    fun submit(cb: (T) -> Unit, send: (requestId: Long) -> Unit) {
        val started = synchronized(lock) {
            if (inFlight == null) begin(cb) else {
                waiting.addLast(cb to send)
                null
            }
        }
        if (started != null) launch(started, send)
    }

    /**
     * Completes the request in flight with [value] if [requestId] matches it (a null id
     * is taken to mean the request in flight), then starts the next queued one.
     */
    fun deliver(requestId: Long?, value: T) {
        complete(value) { current -> requestId == null || requestId == current.id }
    }

    /** Drops the in-flight and queued requests without delivering. */
    fun clear() {
        val cancel = synchronized(lock) {
            val c = inFlight?.cancelTimeout
            inFlight = null
            waiting.clear()
            c
        }
        cancel?.invoke()
    }

    private fun complete(value: T, matches: (InFlight<T>) -> Boolean) {
        var next: Pair<InFlight<T>, (Long) -> Unit>? = null
        val finished = synchronized(lock) {
            val current = inFlight ?: return
            if (!matches(current)) return
            inFlight = null
            waiting.removeFirstOrNull()?.let { (cb, send) -> next = begin(cb) to send }
            current
        }
        finished.cancelTimeout()
        runOnEdtOrNow { finished.cb(value) }
        next?.let { (request, send) -> launch(request, send) }
    }

    /** Must hold [lock]. */
    private fun begin(cb: (T) -> Unit): InFlight<T> = InFlight(nextId++, cb).also { inFlight = it }

    private fun launch(request: InFlight<T>, send: (Long) -> Unit) {
        request.cancelTimeout = timeouts.schedule(timeoutMs) {
            complete(timedOut()) { current -> current === request }
        }
        send(request.id)
    }
}
