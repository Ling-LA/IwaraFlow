package com.ling.iwaraflow

import android.graphics.RectF

/** Guide bands use the same full item coordinates as FullscreenGesture, never redivide a cropped area. */
internal object PlaybackGuideLayout {
    fun verticalBands(surface: RectF, bands: List<RectF> = List(3) { RectF() }): List<RectF> {
        for (i in 0..2) bands[i].set(surface.left, surface.top + surface.height()*i/3f,
            surface.right, surface.top + surface.height()*(i+1)/3f)
        return bands
    }

    fun clearLabelArea(band: RectF, available: RectF, controls: List<RectF>, out: RectF = RectF(), gap: Float = 0f): RectF {
        out.setEmpty()
        largestClearPiece(maxOf(band.left, available.left), maxOf(band.top, available.top),
            minOf(band.right, available.right), minOf(band.bottom, available.bottom), controls, 0, gap, out)
        return out
    }

    // At most four controls. Visit the same top / bottom / left / right pieces in order,
    // without allocating lists and rectangles at every overlap during measurement.
    private fun largestClearPiece(left: Float, top: Float, right: Float, bottom: Float,
                                  controls: List<RectF>, start: Int, gap: Float, best: RectF) {
        if (left >= right || top >= bottom || (right-left)*(bottom-top) <= best.width()*best.height()) return
        for (i in start until controls.size) {
            val c = controls[i]
            val l = maxOf(left, c.left-gap)
            val r = minOf(right, c.right+gap)
            val t = maxOf(top, c.top-gap)
            val b = minOf(bottom, c.bottom+gap)
            if (l >= r || t >= b) continue
            largestClearPiece(left, top, right, t, controls, i+1, gap, best)
            largestClearPiece(left, b, right, bottom, controls, i+1, gap, best)
            largestClearPiece(left, t, l, b, controls, i+1, gap, best)
            largestClearPiece(r, t, right, b, controls, i+1, gap, best)
            return
        }
        best.set(left, top, right, bottom)
    }
}
