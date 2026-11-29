package com.makoallc.wordshelper.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.makoallc.wordshelper.core.Detection
import com.makoallc.wordshelper.core.Move
import com.makoallc.wordshelper.core.RectD
import com.makoallc.wordshelper.core.boardRectImage
import com.makoallc.wordshelper.core.cellRectImage
import com.makoallc.wordshelper.core.imageToScreen

/**
 * The live overlay: a full-display window the capture service draws
 * the current suggestion into — the move's cells highlighted on the
 * board plus a "WORD · NN pts" label. The window is created with
 * FLAG_NOT_TOUCHABLE / FLAG_NOT_FOCUSABLE, so every touch passes
 * through to the game: the overlay only ever shows the move, it never
 * plays it.
 *
 * Coordinates: the core maps detection rects from capture-frame space
 * to screen space (the display rect at the origin), and this view
 * draws in that display space — compensating for the overlay
 * window's measured on-screen origin (issue #68): on Brandon's S25
 * the window's top is inset ~102px from the display top, so drawing
 * display coordinates uncompensated would put the solution ~102px
 * too low. [onDraw] translates the canvas by the measured origin;
 * on a device whose window sits at the display origin the
 * translation is zero.
 *
 * The origin is measured fresh in [onDraw], at the moment of use
 * (issue #70): a window can be repositioned by a pure move — same
 * size, new position — with no new layout pass, so a value cached
 * in [onLayout] can be stale by draw time. Beta.27 cached it and
 * the highlight landed one cell too high on the S25: the cached
 * (0, 103) was applied after the window had settled at the display
 * origin. The framing overlay defends against the same staleness
 * by re-measuring at Confirm; this view re-measures every draw.
 */
class LiveOverlayView(context: Context) : View(context) {

    private var frameWidth = 0
    private var frameHeight = 0
    private var displayWidth = 0
    private var displayHeight = 0
    private var detection: Detection? = null
    private var move: Move? = null

    /** This view's on-screen origin (issue #68): display = view + origin. */
    private var originX = 0
    private var originY = 0

    /** The measured on-screen origin, for the live-read diagnostic. */
    fun measuredOrigin(): IntArray = intArrayOf(originX, originY)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        originX = loc[0]
        originY = loc[1]
    }

    private val cellFill = Paint().apply {
        color = Color.argb(120, 76, 175, 80)
        style = Paint.Style.FILL
    }
    private val cellEdge = Paint().apply {
        color = Color.rgb(46, 125, 50)
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }
    private val boardEdge = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }
    private val labelBg = Paint().apply {
        color = Color.argb(225, 27, 94, 32)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val labelText = Paint().apply {
        color = Color.WHITE
        textSize = 52f
        isAntiAlias = true
        isFakeBoldText = true
    }

    fun showSolution(
        frameWidth: Int,
        frameHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        detection: Detection,
        move: Move?,
    ) {
        this.frameWidth = frameWidth
        this.frameHeight = frameHeight
        this.displayWidth = displayWidth
        this.displayHeight = displayHeight
        this.detection = detection
        this.move = move
        postInvalidate()
    }

    fun clearSolution() {
        detection = null
        move = null
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val det = detection ?: return
        if (!det.ok || frameWidth <= 0 || frameHeight <= 0) return
        // Measure the origin NOW, at the moment of use (issue #70):
        // the window may have been repositioned by a pure move
        // since the last layout, which leaves a cached onLayout
        // value stale — beta.27's highlight sat one cell too high
        // that way. A fresh measurement here always matches the
        // placement this draw actually lands on.
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        originX = loc[0]
        originY = loc[1]
        canvas.save()
        // Drawing coordinates are display coordinates; the canvas
        // is in view coordinates, offset by the window's origin.
        canvas.translate(-originX.toFloat(), -originY.toFloat())
        drawSolution(canvas, det)
        canvas.restore()
    }

    private fun drawSolution(canvas: Canvas, det: Detection) {
        val screen = RectD(0.0, 0.0, displayWidth.toDouble(), displayHeight.toDouble())
        fun map(r: RectD): RectF {
            val s = imageToScreen(r, frameWidth, frameHeight, screen)
            return RectF(s.x0.toFloat(), s.y0.toFloat(), s.x1.toFloat(), s.y1.toFloat())
        }

        val board = map(boardRectImage(det))
        canvas.drawRect(board, boardEdge)

        val mv = move ?: return
        for (r in mv.startRow..mv.endRow) {
            for (c in mv.startCol..mv.endCol) {
                val cell = map(cellRectImage(det, r, c))
                canvas.drawRect(cell, cellFill)
                canvas.drawRect(cell, cellEdge)
            }
        }

        // Label: above the board when there is room, else below it,
        // else inside the top edge.
        val text = "${mv.word} · ${mv.score} pts"
        val tw = labelText.measureText(text)
        val padX = 28f
        val padY = 18f
        val th = labelText.textSize
        val labelW = tw + padX * 2
        val labelH = th + padY * 2
        var lx = board.left
        if (lx + labelW > displayWidth) lx = displayWidth - labelW
        if (lx < 0f) lx = 0f
        var ly = board.top - labelH - 12f
        if (ly < 0f) {
            ly = board.bottom + 12f
            if (ly + labelH > displayHeight) ly = board.top + 12f
        }
        val bg = RectF(lx, ly, lx + labelW, ly + labelH)
        canvas.drawRoundRect(bg, 18f, 18f, labelBg)
        canvas.drawText(text, lx + padX, ly + padY + th * 0.85f, labelText)
    }
}
