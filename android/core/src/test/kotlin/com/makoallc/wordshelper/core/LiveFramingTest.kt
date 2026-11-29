package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #54: the live reframe watchdog and the board-readability
 * judgement. Thresholds were set from measurements on real frames:
 * real boards read layout agree 29-36 / disagree 0-4; non-board
 * regions agree 0-2; misaligned frames agree 4-5 / disagree 9-11.
 */
class LiveFramingTest {

    private fun det(ok: Boolean = true, agree: Int, disagree: Int) = Detection(
        ok = ok, fingerprintAgree = agree, fingerprintDisagree = disagree,
        fingerprintUsed = disagree == 0 && agree >= 8,
    )

    @Test
    fun realBoardReadsAreReadable() {
        assertTrue(boardReadsAsBoard(det(agree = 36, disagree = 0)))
        assertTrue(boardReadsAsBoard(det(agree = 30, disagree = 0)))
        assertTrue(boardReadsAsBoard(det(agree = 29, disagree = 0)))
        // The purple-theme board whose strict fingerprint adoption
        // failed on 4 misread bonus cells must still read as a board.
        assertTrue(boardReadsAsBoard(det(agree = 32, disagree = 4)))
    }

    @Test
    fun nonBoardAndMisalignedReadsAreUnreadable() {
        assertFalse(boardReadsAsBoard(det(agree = 2, disagree = 3))) // notification shade
        assertFalse(boardReadsAsBoard(det(agree = 0, disagree = 0))) // plain app screen
        assertFalse(boardReadsAsBoard(det(agree = 5, disagree = 9))) // frame shifted onto header
        assertFalse(boardReadsAsBoard(det(agree = 4, disagree = 10))) // frame over bottom chrome
        assertFalse(boardReadsAsBoard(det(agree = 4, disagree = 11))) // frame over half a board
        assertFalse(boardReadsAsBoard(det(ok = false, agree = 36, disagree = 0)))
    }

    @Test
    fun watchdogFiresOnceAtThreeConsecutiveUnreadable() {
        val w = ReframeWatchdog()
        assertFalse(w.onUnreadable())
        assertFalse(w.onUnreadable())
        assertTrue(w.onUnreadable())
        assertFalse(w.onUnreadable()) // latched: once per streak
        assertFalse(w.onUnreadable())
    }

    @Test
    fun watchdogResetsOnReadable() {
        val w = ReframeWatchdog()
        assertFalse(w.onUnreadable())
        assertFalse(w.onUnreadable())
        w.onReadable()
        assertFalse(w.onUnreadable())
        assertFalse(w.onUnreadable())
        assertTrue(w.onUnreadable())
        w.onReadable()
        assertFalse(w.onUnreadable())
        assertFalse(w.onUnreadable())
        assertTrue(w.onUnreadable()) // a new streak can fire again
    }

    @Test
    fun defaultRackRectCoversTheTilesOfAMeasuredBoard() {
        // Brandon's frame (issue #59), in display pixels on his
        // 1080x2340 phone: the board he placed was (46,720)-
        // (1034,1716); his rack's tiles span y 1881..2048 with the
        // letters at y 1932..2017. The starting rack frame must
        // cover the letters — the previous proportions, anchored
        // to the wrong board, put it on the bar above the rack.
        val rack = defaultRackRect(IntRect(46, 720, 1034, 1716), 2340)
        assertEquals(46, rack.left)
        assertEquals(1034, rack.right)
        assertTrue("rack starts above the letters", rack.top <= 1932)
        assertTrue("rack ends below the letters", rack.bottom >= 2017)
    }

    @Test
    fun shiftedRectsConvertBetweenViewAndDisplayCoordinates() {
        // Issue #68, measured from the issue #66 bundle on the
        // 1080x2340 S25: the framing overlay's on-screen origin was
        // (0, ~102). The rack rect the app stored was (0,1744)-
        // (1079,1908) in view coordinates; the frame as displayed
        // (and as drawn in the read frame itself) sat at +(0,102),
        // on the tiles. Storing the view rect against capture
        // frames is what put the read on the bar above the rack.
        val storedRack = IntRect(0, 1744, 1079, 1908)
        val displayedRack = storedRack.shifted(0, 102)
        assertEquals(IntRect(0, 1846, 1079, 2010), displayedRack)
        // The conversion round-trips exactly, and a zero origin
        // (a device whose overlay window sits at the display
        // origin) is the identity.
        assertEquals(storedRack, displayedRack.shifted(0, -102))
        assertEquals(storedRack, storedRack.shifted(0, 0))
    }

    private fun image(w: Int, h: Int, argb: (Int, Int) -> Int): RasterImage {
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) px[y * w + x] = argb(x, y)
        return RasterImage(w, h, px)
    }

    @Test
    fun screenSignatureStableUnderNoiseAndChangesWithContent() {
        val base = image(80, 160) { x, y ->
            val v = (x * 2 + y) % 200 + 20
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        // Zero-mean per-pixel jitter (capture/encode noise): block
        // averages move by less than a level, so the quantized
        // signature must not change.
        val noisy = image(80, 160) { x, y ->
            val jitter = if ((x + y) % 2 == 0) 3 else -3
            val v = ((x * 2 + y) % 200 + 20 + jitter).coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val other = image(80, 160) { _, _ -> 0xFF101018.toInt() }
        assertEquals(screenSignature(base), screenSignature(base))
        assertEquals(screenSignature(base), screenSignature(noisy))
        assertNotEquals(screenSignature(base), screenSignature(other))
    }
}
