package com.makoallc.wordshelper.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.makoallc.wordshelper.core.IntRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Manual framing (issue #50): shows a still image with a draggable,
 * resizable rectangle over it and LIVE grid lines inside the
 * rectangle, so the user can see the grid sit exactly on the board
 * cells (or the seven rack slots) before confirming.
 *
 * Mode BOARD divides the rectangle into [gridSize] x [gridSize]
 * cells; mode RACK divides it into seven vertical slots. Dragging
 * inside the rectangle moves it; dragging a corner or edge handle
 * resizes it. The rectangle is kept in IMAGE coordinates; the image
 * is drawn FIT_CENTER, the same transform the result overlay uses,
 * so what the user frames is what the detector reads.
 */
class BoardFrameView(context: Context) : View(context) {

    enum class Mode { BOARD, RACK }

    var mode: Mode = Mode.BOARD
        set(value) {
            field = value
            invalidate()
        }

    /** Board divisions in BOARD mode (11 or 15). RACK always shows 7 slots. */
    var gridSize: Int = 11
        set(value) {
            field = value
            invalidate()
        }

    /** Called after the user finishes a drag, with the new rectangle. */
    var onRectSettled: ((IntRect) -> Unit)? = null

    private var bitmap: Bitmap? = null
    private var imageWidth = 0
    private var imageHeight = 0
    private val rect = RectF() // image coordinates

    private val density = resources.displayMetrics.density
    private val handleRadius = 13f * density
    private val touchSlop = 30f * density

    private val imagePaint = Paint().apply { isFilterBitmap = true }
    private val dimPaint = Paint().apply {
        color = Color.argb(130, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint().apply {
        color = Color.argb(200, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        isAntiAlias = true
    }
    private val borderPaint = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        isAntiAlias = true
    }
    private val handlePaint = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val handleEdgePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        isAntiAlias = true
    }

    fun setImage(bitmap: Bitmap, initialRect: IntRect) {
        this.bitmap = bitmap
        imageWidth = bitmap.width
        imageHeight = bitmap.height
        setRect(initialRect)
    }

    fun setRect(r: IntRect) {
        rect.set(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        clampRect()
        invalidate()
    }

    fun getRect(): IntRect = IntRect(
        rect.left.roundToInt(), rect.top.roundToInt(),
        rect.right.roundToInt(), rect.bottom.roundToInt(),
    )

    fun hasImage(): Boolean = bitmap != null

    // ---- coordinate mapping (FIT_CENTER, same as BoardOverlayView) ----

    private fun scale(): Float =
        if (imageWidth <= 0 || imageHeight <= 0 || width == 0 || height == 0) 1f
        else min(width.toFloat() / imageWidth, height.toFloat() / imageHeight)

    private fun originX(): Float = (width - imageWidth * scale()) / 2f
    private fun originY(): Float = (height - imageHeight * scale()) / 2f
    private fun viewX(imageX: Float): Float = originX() + imageX * scale()
    private fun viewY(imageY: Float): Float = originY() + imageY * scale()
    private fun imageX(viewX: Float): Float = (viewX - originX()) / scale()
    private fun imageY(viewY: Float): Float = (viewY - originY()) / scale()

    /** The eight handle centres in image coordinates: corners then edge midpoints. */
    private fun handles(): List<Pair<Float, Float>> {
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        return listOf(
            rect.left to rect.top, cx to rect.top, rect.right to rect.top,
            rect.right to cy, rect.right to rect.bottom, cx to rect.bottom,
            rect.left to rect.bottom, rect.left to cy,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        if (imageWidth <= 0 || width == 0) return
        val dst = RectF(
            originX(), originY(),
            originX() + imageWidth * scale(), originY() + imageHeight * scale(),
        )
        canvas.drawBitmap(bmp, null, dst, imagePaint)

        val l = viewX(rect.left)
        val t = viewY(rect.top)
        val r = viewX(rect.right)
        val b = viewY(rect.bottom)
        // Dim everything outside the frame.
        canvas.drawRect(dst.left, dst.top, dst.right, t, dimPaint)
        canvas.drawRect(dst.left, b, dst.right, dst.bottom, dimPaint)
        canvas.drawRect(dst.left, t, l, b, dimPaint)
        canvas.drawRect(r, t, dst.right, b, dimPaint)

        // Live grid lines.
        val cols = if (mode == Mode.RACK) 7 else gridSize
        val rows = if (mode == Mode.RACK) 1 else gridSize
        for (i in 1 until cols) {
            val x = l + (r - l) * i / cols
            canvas.drawLine(x, t, x, b, gridPaint)
        }
        for (i in 1 until rows) {
            val y = t + (b - t) * i / rows
            canvas.drawLine(l, y, r, y, gridPaint)
        }
        canvas.drawRect(l, t, r, b, borderPaint)
        for ((hx, hy) in handles()) {
            canvas.drawCircle(viewX(hx), viewY(hy), handleRadius, handlePaint)
            canvas.drawCircle(viewX(hx), viewY(hy), handleRadius, handleEdgePaint)
        }
    }

    // ---- dragging ----

    private var dragHandle = -1 // -1 = move whole rect, -2 = none
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragHandle = hitHandle(event.x, event.y)
                if (dragHandle == -2) {
                    val ix = imageX(event.x)
                    val iy = imageY(event.y)
                    dragHandle = if (ix >= rect.left && ix <= rect.right &&
                        iy >= rect.top && iy <= rect.bottom
                    ) {
                        -1
                    } else {
                        -2
                    }
                }
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(dragHandle != -2)
                return dragHandle != -2
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragHandle == -2) return false
                val dx = imageX(event.x) - imageX(lastX)
                val dy = imageY(event.y) - imageY(lastY)
                lastX = event.x
                lastY = event.y
                applyDrag(dx, dy)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragHandle != -2) onRectSettled?.invoke(getRect())
                dragHandle = -2
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitHandle(vx: Float, vy: Float): Int {
        val hs = handles()
        var best = -2
        var bestDist = touchSlop
        for (i in hs.indices) {
            val d = max(abs(viewX(hs[i].first) - vx), abs(viewY(hs[i].second) - vy))
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val minW = if (mode == Mode.RACK) 140f else 120f
        val minH = if (mode == Mode.RACK) 30f else 120f
        when (dragHandle) {
            -1 -> rect.offset(dx, dy)
            0 -> { rect.left += dx; rect.top += dy }
            1 -> rect.top += dy
            2 -> { rect.right += dx; rect.top += dy }
            3 -> rect.right += dx
            4 -> { rect.right += dx; rect.bottom += dy }
            5 -> rect.bottom += dy
            6 -> { rect.left += dx; rect.bottom += dy }
            7 -> rect.left += dx
        }
        if (dragHandle >= 0) {
            if (rect.width() < minW) {
                if (dragHandle in listOf(0, 6, 7)) rect.left = rect.right - minW
                if (dragHandle in listOf(2, 3, 4)) rect.right = rect.left + minW
            }
            if (rect.height() < minH) {
                if (dragHandle in listOf(0, 1, 2)) rect.top = rect.bottom - minH
                if (dragHandle in listOf(4, 5, 6)) rect.bottom = rect.top + minH
            }
        }
        clampRect()
    }

    private fun clampRect() {
        if (imageWidth <= 0 || imageHeight <= 0) return
        val w = min(rect.width(), imageWidth.toFloat())
        val h = min(rect.height(), imageHeight.toFloat())
        if (rect.left < 0) rect.left = 0f
        if (rect.top < 0) rect.top = 0f
        if (rect.left + w > imageWidth) rect.left = imageWidth - w
        if (rect.top + h > imageHeight) rect.top = imageHeight - h
        rect.right = rect.left + w
        rect.bottom = rect.top + h
    }
}
