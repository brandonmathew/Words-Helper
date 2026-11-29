package com.makoallc.wordshelper.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.makoallc.wordshelper.core.IntRect
import com.makoallc.wordshelper.core.RackSlot
import com.makoallc.wordshelper.core.RackSlotState
import com.makoallc.wordshelper.core.defaultRackRect
import com.makoallc.wordshelper.core.shifted
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Live framing (issue #54, Brandon's design): a TOUCHABLE overlay
 * window shown directly over the running game. The board frame
 * (with live grid lines) and the rack frame (7 slot dividers) are
 * dragged over the real board and rack underneath — no still image
 * is involved, so there is no letterboxing and no shade problem.
 *
 * Coordinate spaces (issue #68): everything outside this view —
 * the service's stored frames, the capture frames, the reader —
 * lives in DISPLAY coordinates. Everything inside this view
 * (drawing, dragging) lives in VIEW coordinates, and the two are
 * offset by this view's on-screen origin: on Brandon's S25 the
 * overlay window's top is inset ~102px from the display top
 * (status-bar/cutout strip) despite FLAG_LAYOUT_IN_SCREEN, so a
 * frame the user placed on the tiles at display y 1846 has view
 * y 1744. Until issue #68 the view's rects were stored unconverted
 * and every live framed read ran ~102px too high. The conversion
 * happens exactly at the boundaries: [setup] takes display
 * coordinates, the Confirm callback reports display coordinates,
 * and [refreshOrigin] keeps the frames' display positions stable
 * when the measured origin changes (e.g. at first layout).
 *
 * Stage FRAME: drag inside a frame to move it, drag its handles to
 * resize; tap the other frame to make it active. The control bar
 * carries the board-size toggle, a No rack toggle, Cancel and
 * Confirm.
 *
 * Stage SLOTS (only when the framed rack read has glyph-less
 * slots): the seven slots are shown large; under each glyph-less
 * slot are its "Empty" / "Wild card" buttons (the reader's guess
 * pre-selected, one tap to flip), with Back and Solve controls.
 */
class FramingOverlayView(context: Context) : View(context) {

    enum class Stage { FRAME, SLOTS }

    var stage: Stage = Stage.FRAME
        private set

    var onConfirm: ((board: IntRect, size: Int, rack: IntRect?) -> Unit)? = null
    var onCancel: (() -> Unit)? = null
    var onSlotsDone: ((List<RackSlot>) -> Unit)? = null
    var onSlotsBack: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // ---- coordinate space (issue #68) ----
    /**
     * This view's on-screen origin: display = view + origin.
     * Measured with [getLocationOnScreen]; (0, 0) until the first
     * layout, and on any device whose overlay window really does
     * sit at the display origin.
     */
    private var originX = 0
    private var originY = 0

    /** The measured on-screen origin, for the live-read diagnostic. */
    fun measuredOrigin(): IntArray = intArrayOf(originX, originY)

    /**
     * Re-measures the on-screen origin; if it changed, the frames
     * shift by the difference so their DISPLAY positions — the
     * only thing the user has placed by eye — stay exactly where
     * they were. Runs at layout (the first layout is what turns
     * the (0, 0) placeholder into the real origin) and again at
     * Confirm, so the reported rects use the freshest value.
     */
    private fun refreshOrigin() {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val dx = originX - loc[0]
        val dy = originY - loc[1]
        if (dx != 0 || dy != 0) {
            boardRect.offset(dx.toFloat(), dy.toFloat())
            rackRect.offset(dx.toFloat(), dy.toFloat())
            originX = loc[0]
            originY = loc[1]
            invalidate()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        refreshOrigin()
    }

    // ---- FRAME stage state (view pixels; display = view + origin) ----
    private val boardRect = RectF()
    private val rackRect = RectF()
    private var hasRack = true
    private var gridSize = 11
    private var activeBoard = true

    /**
     * Whether the user has taken charge of the rack frame (made it
     * active or dragged it). Until then the rack frame is a
     * starting guess that FOLLOWS the board frame: in issue #59
     * the guess stayed anchored to the un-dragged default board
     * while the user placed the board frame lower, and the rack
     * frame ended up on the bar above the tiles.
     */
    private var rackTouched = false

    // ---- SLOTS stage state ----
    private val slotStates = MutableList(7) { RackSlot(RackSlotState.EMPTY) }

    /**
     * Seeds the frames. [board] and [rack] are DISPLAY coordinates
     * (the space the service stores and the reader uses); they are
     * converted to view coordinates here, and [refreshOrigin]
     * re-corrects them when the first layout measures the real
     * origin (setup runs before the view is added to the window).
     */
    fun setup(
        board: IntRect,
        size: Int,
        rack: IntRect?,
        rackEnabled: Boolean,
        rackPlaced: Boolean = false,
    ) {
        val b = board.shifted(-originX, -originY)
        boardRect.set(
            b.left.toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom.toFloat(),
        )
        if (rack != null) {
            val r = rack.shifted(-originX, -originY)
            rackRect.set(
                r.left.toFloat(), r.top.toFloat(),
                r.right.toFloat(), r.bottom.toFloat(),
            )
        }
        hasRack = rackEnabled
        gridSize = size
        activeBoard = true
        rackTouched = rackPlaced
        stage = Stage.FRAME
        invalidate()
    }

    /** Makes the rack frame the active one (issue #59's reframe bounce). */
    fun activateRack() {
        if (!hasRack) return
        activeBoard = false
        rackTouched = true
        invalidate()
    }

    fun showSlotsStage(slots: List<RackSlot>) {
        for (i in 0 until 7) {
            slotStates[i] = slots.getOrElse(i) { RackSlot(RackSlotState.EMPTY) }
        }
        stage = Stage.SLOTS
        invalidate()
    }

    fun showFrameStage() {
        stage = Stage.FRAME
        invalidate()
    }

    // ---- paints ----
    private val dimPaint = Paint().apply {
        color = Color.argb(150, 0, 0, 0)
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
    private val inactiveBorderPaint = Paint().apply {
        color = Color.argb(160, 255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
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
    private val barPaint = Paint().apply {
        color = Color.argb(225, 33, 33, 33)
        style = Paint.Style.FILL
    }
    private val buttonPaint = Paint().apply {
        color = Color.argb(255, 66, 66, 66)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val buttonActivePaint = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val buttonTextPaint = Paint().apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }
    private val buttonActiveTextPaint = Paint().apply {
        color = Color.BLACK
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }
    private val titlePaint = Paint().apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
        isFakeBoldText = true
    }
    private val slotBoxPaint = Paint().apply {
        color = Color.argb(255, 245, 238, 200)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val slotTextPaint = Paint().apply {
        color = Color.rgb(33, 33, 33)
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
        isFakeBoldText = true
    }

    // ---- FRAME stage layout ----

    private fun barRect(): RectF = RectF(0f, height - dp(64f), width.toFloat(), height.toFloat())

    private data class BarButton(val id: String, val label: String, val rect: RectF, val active: Boolean)

    private fun barButtons(): List<BarButton> {
        val bar = barRect()
        val labels = listOf(
            Triple("board", "Board", activeBoard),
            Triple("rack", "Rack", !activeBoard && hasRack),
            Triple("size", if (gridSize == 11) "11 × 11" else "15 × 15", false),
            Triple("norack", "No rack", !hasRack),
            Triple("cancel", "Cancel", false),
            Triple("confirm", "Confirm", true),
        )
        val w = bar.width() / labels.size
        return labels.mapIndexed { i, (id, label, active) ->
            BarButton(
                id, label,
                RectF(
                    bar.left + i * w + dp(4f), bar.top + dp(8f),
                    bar.left + (i + 1) * w - dp(4f), bar.bottom - dp(8f),
                ),
                active,
            )
        }
    }

    private fun activeRect(): RectF = if (activeBoard) boardRect else rackRect

    private fun handles(r: RectF): List<Pair<Float, Float>> {
        val cx = (r.left + r.right) / 2f
        val cy = (r.top + r.bottom) / 2f
        return listOf(
            r.left to r.top, cx to r.top, r.right to r.top,
            r.right to cy, r.right to r.bottom, cx to r.bottom,
            r.left to r.bottom, r.left to cy,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        when (stage) {
            Stage.FRAME -> drawFrameStage(canvas)
            Stage.SLOTS -> drawSlotsStage(canvas)
        }
    }

    private fun drawFrameRect(canvas: Canvas, r: RectF, cols: Int, rows: Int, active: Boolean) {
        for (i in 1 until cols) {
            val x = r.left + r.width() * i / cols
            canvas.drawLine(x, r.top, x, r.bottom, gridPaint)
        }
        for (i in 1 until rows) {
            val y = r.top + r.height() * i / rows
            canvas.drawLine(r.left, y, r.right, y, gridPaint)
        }
        canvas.drawRect(r, if (active) borderPaint else inactiveBorderPaint)
        if (active) {
            val hr = dp(13f)
            for ((hx, hy) in handles(r)) {
                canvas.drawCircle(hx, hy, hr, handlePaint)
                canvas.drawCircle(hx, hy, hr, handleEdgePaint)
            }
        }
    }

    private fun drawFrameStage(canvas: Canvas) {
        drawFrameRect(canvas, boardRect, gridSize, gridSize, activeBoard)
        if (hasRack) drawFrameRect(canvas, rackRect, 7, 1, !activeBoard)
        val bar = barRect()
        canvas.drawRect(bar, barPaint)
        buttonTextPaint.textSize = dp(15f)
        buttonActiveTextPaint.textSize = dp(15f)
        for (b in barButtons()) {
            canvas.drawRoundRect(b.rect, dp(8f), dp(8f), if (b.active) buttonActivePaint else buttonPaint)
            val paint = if (b.active) buttonActiveTextPaint else buttonTextPaint
            val ty = b.rect.centerY() - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(b.label, b.rect.centerX(), ty, paint)
        }
    }

    // ---- SLOTS stage layout ----

    private fun slotBoxRects(): List<RectF> {
        val n = 7
        val gap = dp(6f)
        val totalW = width * 0.94f
        val boxW = (totalW - gap * (n - 1)) / n
        val boxH = boxW * 1.25f
        val left = (width - totalW) / 2f
        val top = height * 0.30f
        return (0 until n).map { i ->
            RectF(left + i * (boxW + gap), top, left + i * (boxW + gap) + boxW, top + boxH)
        }
    }

    /** (Empty button, Wild card button) under slot i. */
    private fun slotButtonRects(i: Int): Pair<RectF, RectF> {
        val box = slotBoxRects()[i]
        val h = dp(40f)
        val gap = dp(6f)
        val empty = RectF(box.left, box.bottom + gap, box.right, box.bottom + gap + h)
        val wild = RectF(box.left, empty.bottom + gap, box.right, empty.bottom + gap + h)
        return empty to wild
    }

    private fun slotsActionRects(): Pair<RectF, RectF> {
        val w = width * 0.30f
        val h = dp(56f)
        val top = height * 0.30f + (width * 0.94f / 7f) * 1.25f + dp(110f)
        val back = RectF(width / 2f - w - dp(8f), top, width / 2f - dp(8f), top + h)
        val solve = RectF(width / 2f + dp(8f), top, width / 2f + dp(8f) + w, top + h)
        return back to solve
    }

    private fun drawSlotsStage(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
        titlePaint.textSize = dp(20f)
        canvas.drawText(
            "Check the rack slots", width / 2f, height * 0.30f - dp(56f), titlePaint,
        )
        titlePaint.textSize = dp(14f)
        canvas.drawText(
            "A slot with no letter: Empty = no tile, Wild card = blank tile",
            width / 2f, height * 0.30f - dp(30f), titlePaint,
        )
        val boxes = slotBoxRects()
        slotTextPaint.textSize = dp(30f)
        // Fit the slot-button labels to their buttons: at the
        // drawn size "Wild card" measured wider than a slot on
        // Brandon's phone and the labels ran together (issue #59).
        var labelSize = dp(12f)
        buttonTextPaint.textSize = labelSize
        val labelW = buttonTextPaint.measureText("Wild card")
        val avail = boxes[0].width() - dp(6f)
        if (labelW > avail) labelSize = labelSize * avail / labelW
        buttonTextPaint.textSize = labelSize
        buttonActiveTextPaint.textSize = labelSize
        for (i in 0 until 7) {
            val box = boxes[i]
            canvas.drawRoundRect(box, dp(8f), dp(8f), slotBoxPaint)
            val slot = slotStates[i]
            val glyph = when (slot.state) {
                RackSlotState.LETTER -> slot.letter.toString()
                RackSlotState.BLANK -> "?"
                RackSlotState.EMPTY -> "·"
            }
            val ty = box.centerY() - (slotTextPaint.descent() + slotTextPaint.ascent()) / 2f
            canvas.drawText(glyph, box.centerX(), ty, slotTextPaint)
            if (slot.state != RackSlotState.LETTER) {
                val (emptyR, wildR) = slotButtonRects(i)
                val emptyActive = slot.state == RackSlotState.EMPTY
                canvas.drawRoundRect(
                    emptyR, dp(6f), dp(6f),
                    if (emptyActive) buttonActivePaint else buttonPaint,
                )
                canvas.drawRoundRect(
                    wildR, dp(6f), dp(6f),
                    if (!emptyActive) buttonActivePaint else buttonPaint,
                )
                var p = if (emptyActive) buttonActiveTextPaint else buttonTextPaint
                canvas.drawText(
                    "Empty", emptyR.centerX(),
                    emptyR.centerY() - (p.descent() + p.ascent()) / 2f, p,
                )
                p = if (!emptyActive) buttonActiveTextPaint else buttonTextPaint
                canvas.drawText(
                    "Wild card", wildR.centerX(),
                    wildR.centerY() - (p.descent() + p.ascent()) / 2f, p,
                )
            }
        }
        val (back, solve) = slotsActionRects()
        buttonTextPaint.textSize = dp(16f)
        buttonActiveTextPaint.textSize = dp(16f)
        canvas.drawRoundRect(back, dp(8f), dp(8f), buttonPaint)
        canvas.drawRoundRect(solve, dp(8f), dp(8f), buttonActivePaint)
        canvas.drawText(
            "Back", back.centerX(),
            back.centerY() - (buttonTextPaint.descent() + buttonTextPaint.ascent()) / 2f,
            buttonTextPaint,
        )
        canvas.drawText(
            "Solve", solve.centerX(),
            solve.centerY() - (buttonActiveTextPaint.descent() + buttonActiveTextPaint.ascent()) / 2f,
            buttonActiveTextPaint,
        )
    }

    // ---- touch ----

    private var dragHandle = -2 // -1 = move, >=0 = handle index, -2 = none
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return when (stage) {
            Stage.FRAME -> onTouchFrame(event)
            Stage.SLOTS -> onTouchSlots(event)
        }
    }

    private fun onTouchFrame(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                for (b in barButtons()) {
                    if (b.rect.contains(event.x, event.y)) {
                        onBarButton(b.id)
                        return true
                    }
                }
                // Tapping the inactive frame makes it active.
                val other = if (activeBoard) rackRect else boardRect
                if (hasRack && other.contains(event.x, event.y) &&
                    !activeRect().contains(event.x, event.y)
                ) {
                    activeBoard = !activeBoard
                    if (!activeBoard) rackTouched = true
                }
                dragHandle = hitHandle(event.x, event.y)
                if (dragHandle == -2 && activeRect().contains(event.x, event.y)) {
                    dragHandle = -1
                }
                lastX = event.x
                lastY = event.y
                invalidate()
                return dragHandle != -2
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragHandle == -2) return false
                applyDrag(event.x - lastX, event.y - lastY)
                lastX = event.x
                lastY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val was = dragHandle != -2
                dragHandle = -2
                return was
            }
        }
        return super.onTouchEvent(event)
    }

    private fun onBarButton(id: String) {
        when (id) {
            "board" -> activeBoard = true
            "rack" -> if (hasRack) {
                activeBoard = false
                rackTouched = true
            }
            "size" -> gridSize = if (gridSize == 11) 15 else 11
            "norack" -> {
                hasRack = !hasRack
                if (!hasRack) {
                    activeBoard = true
                } else if (!rackTouched) {
                    val guess = defaultRackRect(boardRect.toIntRect(), height)
                    rackRect.set(
                        guess.left.toFloat(), guess.top.toFloat(),
                        guess.right.toFloat(), guess.bottom.toFloat(),
                    )
                }
            }
            "cancel" -> {
                onCancel?.invoke()
                return
            }
            "confirm" -> {
                // Report the frames in DISPLAY coordinates — the
                // frame as it stands on the display at Confirm is
                // the rect the reader must use (issue #68).
                refreshOrigin()
                onConfirm?.invoke(
                    boardRect.toIntRect().shifted(originX, originY),
                    gridSize,
                    if (hasRack) rackRect.toIntRect().shifted(originX, originY) else null,
                )
                return
            }
        }
        invalidate()
    }

    private fun hitHandle(vx: Float, vy: Float): Int {
        val hs = handles(activeRect())
        var best = -2
        var bestDist = dp(30f)
        for (i in hs.indices) {
            val d = max(abs(hs[i].first - vx), abs(hs[i].second - vy))
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val r = activeRect()
        val minW = if (r === boardRect) dp(120f) else dp(200f)
        val minH = if (r === boardRect) dp(120f) else dp(36f)
        when (dragHandle) {
            -1 -> r.offset(dx, dy)
            0 -> { r.left += dx; r.top += dy }
            1 -> r.top += dy
            2 -> { r.right += dx; r.top += dy }
            3 -> r.right += dx
            4 -> { r.right += dx; r.bottom += dy }
            5 -> r.bottom += dy
            6 -> { r.left += dx; r.bottom += dy }
            7 -> r.left += dx
        }
        if (dragHandle >= 0) {
            if (r.width() < minW) {
                if (dragHandle in listOf(0, 6, 7)) r.left = r.right - minW
                if (dragHandle in listOf(2, 3, 4)) r.right = r.left + minW
            }
            if (r.height() < minH) {
                if (dragHandle in listOf(0, 1, 2)) r.top = r.bottom - minH
                if (dragHandle in listOf(4, 5, 6)) r.bottom = r.top + minH
            }
        }
        // Clamp inside the display.
        val w = r.width()
        val h = r.height()
        if (r.left < 0) r.left = 0f
        if (r.top < 0) r.top = 0f
        if (r.left + w > width) r.left = width - w
        if (r.top + h > height) r.top = height - h
        r.right = r.left + w
        r.bottom = r.top + h
        if (r === rackRect) {
            rackTouched = true
        } else if (!rackTouched && hasRack) {
            // The rack frame is still a starting guess: keep it
            // under the board frame the user is placing (issue #59).
            val guess = defaultRackRect(boardRect.toIntRect(), height)
            rackRect.set(
                guess.left.toFloat(), guess.top.toFloat(),
                guess.right.toFloat(), guess.bottom.toFloat(),
            )
        }
    }

    private fun onTouchSlots(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_DOWN) return false
        val (back, solve) = slotsActionRects()
        if (back.contains(event.x, event.y)) {
            onSlotsBack?.invoke()
            return true
        }
        if (solve.contains(event.x, event.y)) {
            onSlotsDone?.invoke(slotStates.toList())
            return true
        }
        for (i in 0 until 7) {
            if (slotStates[i].state == RackSlotState.LETTER) continue
            val (emptyR, wildR) = slotButtonRects(i)
            if (emptyR.contains(event.x, event.y)) {
                slotStates[i] = RackSlot(RackSlotState.EMPTY)
                invalidate()
                return true
            }
            if (wildR.contains(event.x, event.y)) {
                slotStates[i] = RackSlot(RackSlotState.BLANK)
                invalidate()
                return true
            }
        }
        return false
    }

    private fun RectF.toIntRect(): IntRect = IntRect(
        left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt(),
    )
}
