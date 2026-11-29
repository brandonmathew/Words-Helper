package com.makoallc.wordshelper.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A sensible starting rack frame: just under the framed board,
 * sized from the board. The proportions are measured on the
 * standard Words With Friends layout (Brandon's frame,
 * 2026-11-28): the rack tiles start about 0.15 board-heights
 * below the board's bottom edge (the "letters left" bar sits in
 * between) and stand about 0.18 board-heights tall. It is only a
 * starting guess — the user drags it onto the real rack — but it
 * must start ON the tiles: the previous guess (gap 0.09, height
 * 0.16) combined with the live flow anchoring it to the
 * un-dragged default board landed it on the bar above the rack,
 * where it read as seven empty slots (issue #59).
 */
fun defaultRackRect(board: IntRect, displayHeight: Int): IntRect {
    val boardH = (board.bottom - board.top).toDouble()
    val rackH = maxOf(36.0, boardH * 0.18)
    var top = board.bottom + boardH * 0.15
    if (top + rackH > displayHeight) top = displayHeight - rackH
    if (top < 0) top = 0.0
    return IntRect(
        board.left, top.roundToInt(), board.right, (top + rackH).roundToInt(),
    )
}

/**
 * This rectangle shifted by ([dx], [dy]) — the whole of the
 * conversion between the framing overlay's VIEW coordinates and
 * the capture/display coordinates everything outside the view
 * uses (issue #68). The overlay window's on-screen origin is NOT
 * the display's origin on Brandon's S25: measured from the
 * issue #66 diagnostic bundle, the frames as drawn sat at the
 * stored rects + (0, ~102) — the window's top is inset by the
 * status-bar/cutout strip despite FLAG_LAYOUT_IN_SCREEN — while
 * horizontally the two spaces agree exactly. The user places the
 * frames by eye in view space, so a rect the view reports must be
 * shifted by the view's measured on-screen origin before it can
 * be applied to a capture frame, and a stored rect must be
 * shifted back before the view draws it. On a device whose
 * overlay window does sit at the display origin the shift is
 * (0, 0) and the conversion is the identity.
 */
fun IntRect.shifted(dx: Int, dy: Int): IntRect =
    IntRect(left + dx, top + dy, right + dx, bottom + dy)

/**
 * Live-framing support (issues #54/#57): screen-settle signatures
 * for the settled-screen checks, and the "does the framed region
 * still read as a board" judgement. Since issue #57 that judgement
 * no longer opens anything by itself: it marks the frame stale so
 * solving goes quiet and the Frame board button reappears as the
 * prompt — framing itself starts only on the user's tap.
 */

/** Coarse luminance fingerprint: an 8x8 grid of block averages, 0-255. */
fun frameFingerprint(img: RasterImage): IntArray {
    val grid = 8
    val out = IntArray(grid * grid)
    if (img.width <= 0 || img.height <= 0) return out
    for (gy in 0 until grid) {
        val y0 = gy * img.height / grid
        val y1 = maxOf(y0 + 1, (gy + 1) * img.height / grid)
        for (gx in 0 until grid) {
            val x0 = gx * img.width / grid
            val x1 = maxOf(x0 + 1, (gx + 1) * img.width / grid)
            var sum = 0L
            var n = 0L
            for (y in y0 until y1) {
                for (x in x0 until x1) {
                    val p = img.pixels[y * img.width + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    sum += (r * 299 + g * 587 + b * 114) / 1000
                    n++
                }
            }
            out[gy * grid + gx] = if (n > 0) (sum / n).toInt() else 0
        }
    }
    return out
}

/** Mean absolute per-block difference between two fingerprints (0-255). */
fun fingerprintDistance(a: IntArray, b: IntArray): Double {
    if (a.isEmpty() || b.isEmpty()) return 255.0
    val n = minOf(a.size, b.size)
    var sum = 0L
    for (i in 0 until n) sum += abs(a[i] - b[i])
    return sum.toDouble() / n
}

/**
 * A SettleTracker signature for a whole captured frame: the
 * fingerprint quantized to 8 levels per block, so a static screen
 * produces the same signature across frames despite capture noise,
 * while a different screen (nearly) always produces a different one.
 */
fun screenSignature(img: RasterImage): String {
    val fp = frameFingerprint(img)
    val sb = StringBuilder(fp.size)
    for (v in fp) sb.append('0' + (v / 32).coerceIn(0, 7))
    return sb.toString()
}

/**
 * Does this framed read look like a real board? Judged by the
 * known-layout agreement counts, NOT by the strict fingerprint
 * adoption (one misread bonus cell blocks adoption) and NOT by tile
 * counts (busy screens hallucinate dozens of "tiles").
 *
 * Measured on Brandon's frames (2026-11-28): real boards read
 * agree 29-36 / disagree 0-4; non-board regions (notification
 * shade, the app's own screen) read agree 0-2, and misaligned
 * frames over real boards read agree 4-5 / disagree 9-11. The
 * thresholds sit in the middle of that gap.
 */
fun boardReadsAsBoard(det: Detection): Boolean =
    det.ok && det.fingerprintAgree >= 12 && det.fingerprintDisagree <= det.fingerprintAgree / 3

/**
 * Counts consecutive settled reads that no longer read as a board
 * and fires ONCE per streak when the count reaches [threshold] —
 * the signal that the frame has gone stale because the game view
 * has moved or a different screen is showing: solving goes quiet
 * and the Frame board button reappears (issue #57; it does NOT
 * open the framing overlay by itself). Any readable read resets
 * the streak. Conservative by design: a single bad read (a hand
 * over the screen, a transient popup) never fires it.
 */
class ReframeWatchdog(private val threshold: Int = 3) {

    private var consecutiveUnreadable = 0
    private var fired = false

    /** A settled read that read as a board: reset the streak. */
    fun onReadable() {
        consecutiveUnreadable = 0
        fired = false
    }

    /**
     * A settled read that did not read as a board. Returns true
     * exactly once per streak, when the streak reaches the
     * threshold.
     */
    fun onUnreadable(): Boolean {
        if (fired) return false
        consecutiveUnreadable++
        if (consecutiveUnreadable >= threshold) {
            fired = true
            return true
        }
        return false
    }
}
