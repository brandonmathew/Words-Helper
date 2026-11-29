package com.makoallc.wordshelper.core

/**
 * Live-mode helpers (Stage 3/4), a Kotlin port of the pure-computation
 * parts of windows/src/live.cpp: coordinate mapping between captured
 * frames and the screen, the board signature, and the settle tracker
 * that decides when the live loop solves. On Android the captured
 * frame and the display share one coordinate space (the overlay window
 * covers the display), but every mapping still takes both sizes
 * explicitly so a capture size that differs from the display size is
 * handled the same way as on Windows.
 */

data class RectD(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    fun width(): Double = x1 - x0
    fun height(): Double = y1 - y0
}

/** Board rectangle in image space, from a detection's outer edges. */
fun boardRectImage(det: Detection): RectD =
    RectD(det.left.toDouble(), det.top.toDouble(), det.right.toDouble(), det.bottom.toDouble())

/** One cell's rectangle in image space. */
fun cellRectImage(det: Detection, row: Int, col: Int): RectD {
    val x0 = det.left + col * det.pitchX
    val y0 = det.top + row * det.pitchY
    return RectD(x0, y0, x0 + det.pitchX, y0 + det.pitchY)
}

private fun scaleRect(r: RectD, sx: Double, sy: Double, ox: Double, oy: Double): RectD =
    RectD(r.x0 * sx + ox, r.y0 * sy + oy, r.x1 * sx + ox, r.y1 * sy + oy)

/**
 * Maps a rect from image space to client space (origin at the client
 * area's top-left). imgW/imgH are the captured frame's size;
 * clientW/clientH the client area's size in pixels.
 */
fun imageToClient(r: RectD, imgW: Int, imgH: Int, clientW: Int, clientH: Int): RectD {
    if (imgW <= 0 || imgH <= 0) return r
    return scaleRect(r, clientW.toDouble() / imgW, clientH.toDouble() / imgH, 0.0, 0.0)
}

/**
 * Maps a rect from image space to screen space. clientScreen is the
 * target client area's rectangle in screen coordinates (its width and
 * height are the client size).
 */
fun imageToScreen(r: RectD, imgW: Int, imgH: Int, clientScreen: RectD): RectD {
    if (imgW <= 0 || imgH <= 0) return r
    return scaleRect(
        r, clientScreen.width() / imgW, clientScreen.height() / imgH,
        clientScreen.x0, clientScreen.y0,
    )
}

fun boardRectClient(det: Detection, imgW: Int, imgH: Int, clientW: Int, clientH: Int): RectD =
    imageToClient(boardRectImage(det), imgW, imgH, clientW, clientH)

fun cellRectClient(
    det: Detection, row: Int, col: Int, imgW: Int, imgH: Int, clientW: Int, clientH: Int,
): RectD = imageToClient(cellRectImage(det, row, col), imgW, imgH, clientW, clientH)

fun cellRectScreen(
    det: Detection, row: Int, col: Int, imgW: Int, imgH: Int, clientScreen: RectD,
): RectD = imageToScreen(cellRectImage(det, row, col), imgW, imgH, clientScreen)

/**
 * A string identifying the playable state of a detection: board size,
 * board letters, and rack letters. Two frames with the same signature
 * are the same position for solving purposes. Returns "" when the
 * detection has no board.
 */
fun boardSignature(det: Detection): String {
    if (!det.ok || det.size <= 0) return ""
    val sb = StringBuilder(det.size * det.size + det.rack.length + 8)
    sb.append(det.size)
    sb.append('|')
    for (row in det.board) sb.append(row)
    sb.append('|')
    sb.append(det.rack)
    return sb.toString()
}

/**
 * Decides when the live loop should solve. A board is solved once it
 * has been seen unchanged in [SETTLE_FRAMES] consecutive frames and it
 * differs from the last board already handled (solved or attempted).
 * While a board is animating (tiles still being placed), its signature
 * keeps changing and no solve is triggered.
 */
class SettleTracker {
    companion object {
        const val SETTLE_FRAMES = 2
    }

    private var seen = "" // signature of the latest frame
    private var stableCount = 0 // consecutive frames with signature == seen
    private var handled = "" // last signature solved/attempted
    private var pending = "" // signature observe() last approved for solving

    /** Feed one frame's signature ("" = no board in this frame).
     * Returns true when a solve should start for the current signature. */
    fun observe(signature: String): Boolean {
        if (signature.isEmpty()) {
            seen = ""
            stableCount = 0
            pending = ""
            return false
        }
        if (signature == seen) {
            stableCount++
        } else {
            seen = signature
            stableCount = 1
        }
        if (stableCount >= SETTLE_FRAMES && seen != handled && seen != pending) {
            pending = seen
            return true
        }
        return false
    }

    /** Records that the current signature has been solved (or attempted,
     * e.g. no legal move), so it is not solved again until it changes. */
    fun markHandled() {
        if (pending.isNotEmpty()) handled = pending
        pending = ""
    }

    /** The signature a solve should run for (valid after observe() returned true). */
    fun pendingSignature(): String = pending

    fun reset() {
        seen = ""
        handled = ""
        pending = ""
        stableCount = 0
    }
}

/**
 * True when a captured frame carries no picture: no pixels at all, or
 * every pixel (near-)black. A game that blocks screen capture
 * (FLAG_SECURE) makes MediaProjection deliver black frames; the live
 * loop checks this so it can tell the user capture came back blank
 * instead of failing silently. Scans until the first clearly non-black
 * pixel, so ordinary frames cost one probe in practice.
 */
fun isBlankFrame(img: RasterImage): Boolean {
    if (img.width <= 0 || img.height <= 0 || img.pixels.isEmpty()) return true
    for (v in img.pixels) {
        val r = (v shr 16) and 0xFF
        val g = (v shr 8) and 0xFF
        val b = v and 0xFF
        if (r > 4 || g > 4 || b > 4) return false
    }
    return true
}
