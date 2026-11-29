package com.makoallc.wordshelper.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.makoallc.wordshelper.core.Detection
import com.makoallc.wordshelper.core.Move

/**
 * Draws a detection's board outline and the suggested move's cells over
 * the screenshot shown in the ImageView beneath it. The image is
 * displayed FIT_CENTER, so image pixels map to view pixels by the same
 * centred scale; the overlay recomputes that transform from the image
 * size it is given, keeping the two views in register.
 */
class BoardOverlayView(context: Context) : View(context) {

    private var imageWidth = 0
    private var imageHeight = 0
    private var detection: Detection? = null
    private var move: Move? = null

    private val boardPaint = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }
    private val movePaint = Paint().apply {
        color = Color.argb(140, 76, 175, 80)
        style = Paint.Style.FILL
    }
    private val moveEdgePaint = Paint().apply {
        color = Color.rgb(56, 142, 60)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    fun show(imageWidth: Int, imageHeight: Int, detection: Detection?, move: Move?) {
        this.imageWidth = imageWidth
        this.imageHeight = imageHeight
        this.detection = detection
        this.move = move
        invalidate()
    }

    fun clear() {
        detection = null
        move = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val det = detection ?: return
        if (!det.ok || imageWidth <= 0 || imageHeight <= 0 || width == 0 || height == 0) return
        val scale = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val ox = (width - imageWidth * scale) / 2f
        val oy = (height - imageHeight * scale) / 2f
        fun x(px: Double): Float = ox + (px * scale).toFloat()
        fun y(py: Double): Float = oy + (py * scale).toFloat()

        canvas.drawRect(
            x(det.left.toDouble()), y(det.top.toDouble()),
            x(det.right.toDouble()), y(det.bottom.toDouble()),
            boardPaint,
        )
        val mv = move ?: return
        for (r in mv.startRow..mv.endRow) {
            for (c in mv.startCol..mv.endCol) {
                val cx0 = det.left + c * det.pitchX
                val cy0 = det.top + r * det.pitchY
                val cx1 = det.left + (c + 1) * det.pitchX
                val cy1 = det.top + (r + 1) * det.pitchY
                canvas.drawRect(x(cx0), y(cy0), x(cx1), y(cy1), movePaint)
                canvas.drawRect(x(cx0), y(cy0), x(cx1), y(cy1), moveEdgePaint)
            }
        }
    }
}
