package com.swaroop.excalidraw.plugin.jcef

/**
 * Pure zoom math for the macOS two-finger pinch zoom.
 *
 * Kept free of any Swing/AWT state so it can be unit-tested without a live IDE — the
 * wrapper/Magnificator wiring itself is AWT-coupled and is verified by compile + a
 * `runIde` smoke test instead.
 */
object ZoomMath {

    /**
     * Converts a per-event cumulative magnification delta into a multiplicative zoom scale.
     *
     * Matches the scale formula used by the IDE's own `ZoomingDelegate`:
     * `magnification < 0 ? 1 / (1 - magnification) : 1 + magnification`.
     *
     * @param delta The delta of the cumulative magnification since the last event
     *   (positive = zoom in, negative = zoom out).
     */
    fun scaleForDelta(delta: Double): Double =
        if (delta < 0.0) 1.0 / (1.0 - delta) else 1.0 + delta
}
