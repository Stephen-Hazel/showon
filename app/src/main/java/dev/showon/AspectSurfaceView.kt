package dev.showon

import android.content.Context
import android.view.SurfaceView

/** A SurfaceView that keeps the incoming video's aspect ratio (letterboxed). */
class AspectSurfaceView(context: Context) : SurfaceView(context) {
    private var videoWidth = 0
    private var videoHeight = 0

    fun setVideoSize(width: Int, height: Int) {
        if (width != videoWidth || height != videoHeight) {
            videoWidth = width
            videoHeight = height
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (videoWidth <= 0 || videoHeight <= 0 || maxW == 0 || maxH == 0) {
            setMeasuredDimension(maxW, maxH)
            return
        }
        var w = maxW
        var h = (maxW.toLong() * videoHeight / videoWidth).toInt()
        if (h > maxH) {
            h = maxH
            w = (maxH.toLong() * videoWidth / videoHeight).toInt()
        }
        setMeasuredDimension(w, h)
    }
}
