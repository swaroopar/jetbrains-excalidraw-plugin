package com.swaroop.excalidraw.plugin.jcef

import com.intellij.ui.components.Magnificator
import com.intellij.ui.components.ZoomableViewport
import java.awt.BorderLayout
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * A `ZoomableViewport` wrapper around the JCEF browser component, enabling the macOS
 * two-finger pinch-to-zoom gesture.
 *
 * The IDE's `MacGestureAdapter` dispatches the pinch to the nearest `ZoomableViewport`
 * under the mouse: `gestureBegan` → [magnificationStarted], every gesture event →
 * [magnify] with the cumulative magnification, `gestureEnded` → [magnificationFinished].
 * The wrapper tracks the last cumulative value it saw and converts the per-event delta
 * into a multiplicative [Magnificator] scale via [ZoomMath.scaleForDelta].
 *
 * The `at` point is in the wrapper's coordinate space — the same space the browser
 * component fills, so it is also the cursor position within the page.
 */
class ExcalidrawZoomableViewport(
    browserComponent: JComponent,
    private val onZoom: (scale: Double, at: Point) -> Unit
) : JPanel(BorderLayout()), ZoomableViewport {

    private var myMagnificationPoint: Point? = null

    private var myLastCumulativeMagnification: Double = 0.0

    init {
        add(browserComponent, BorderLayout.CENTER)
    }

    override fun getMagnificator(): Magnificator = Magnificator { scale, at ->
        onZoom(scale, at)
        at
    }

    override fun magnificationStarted(at: Point) {
        myMagnificationPoint = at
        myLastCumulativeMagnification = 0.0
    }

    override fun magnificationFinished(magnification: Double) {
        myMagnificationPoint = null
        myLastCumulativeMagnification = 0.0
    }

    override fun magnify(magnification: Double) {
        val point = myMagnificationPoint ?: return
        val delta = magnification - myLastCumulativeMagnification
        myLastCumulativeMagnification = magnification
        if (delta == 0.0) return
        getMagnificator().magnify(ZoomMath.scaleForDelta(delta), point)
    }
}
