package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Live-mode tests (Stage 3/4, Android): the Kotlin mirror of the
 * geometry, signature and settle-tracker checks in
 * windows/tests/live_tests.cpp, plus the blank-frame test the Android
 * capture path uses to report FLAG_SECURE-style black frames.
 */
class LiveTest {

    private fun sampleDetection(): Detection {
        val board = MutableList(11) { "..........." }
        board[5] = ".....S....."
        return Detection(
            ok = true,
            left = 100, top = 50, right = 650, bottom = 600,
            pitchX = 50.0, pitchY = 50.0,
            size = 11,
            board = board,
            rack = "EANBOT",
        )
    }

    private fun assertRect(what: String, r: RectD, x0: Double, y0: Double, x1: Double, y1: Double) {
        assertTrue(
            "$what: got (${r.x0}, ${r.y0}, ${r.x1}, ${r.y1}) want ($x0, $y0, $x1, $y1)",
            abs(r.x0 - x0) < 1e-9 && abs(r.y0 - y0) < 1e-9 &&
                abs(r.x1 - x1) < 1e-9 && abs(r.y1 - y1) < 1e-9,
        )
    }

    @Test
    fun geometry() {
        val det = sampleDetection()
        // Image-space geometry comes straight from the detection.
        assertRect("board rect in image space", boardRectImage(det), 100.0, 50.0, 650.0, 600.0)
        assertRect("cell rect in image space", cellRectImage(det, 2, 3), 250.0, 150.0, 300.0, 200.0)
        assertRect("first cell in image space", cellRectImage(det, 0, 0), 100.0, 50.0, 150.0, 100.0)
        assertRect("last cell in image space", cellRectImage(det, 10, 10), 600.0, 550.0, 650.0, 600.0)

        // Identity mapping when the frame matches the client size.
        assertRect(
            "image->client identity mapping",
            imageToClient(cellRectImage(det, 2, 3), 1100, 1100, 1100, 1100),
            250.0, 150.0, 300.0, 200.0,
        )
        // Half-size client (frame captured at 200% of the client size).
        assertRect(
            "image->client 0.5x mapping",
            imageToClient(cellRectImage(det, 2, 3), 1100, 1100, 550, 550),
            125.0, 75.0, 150.0, 100.0,
        )
        assertRect(
            "board rect at 0.5x client",
            boardRectClient(det, 1100, 1100, 550, 550),
            50.0, 25.0, 325.0, 300.0,
        )
        // 150% DPI: client is 1.5x the captured frame.
        assertRect(
            "cell rect at 1.5x DPI client",
            cellRectClient(det, 2, 3, 1100, 1100, 1650, 1650),
            375.0, 225.0, 450.0, 300.0,
        )
        // Non-uniform scale (frame and client aspect ratios differ).
        assertRect(
            "image->client non-uniform mapping",
            imageToClient(RectD(100.0, 100.0, 200.0, 200.0), 1000, 500, 500, 500),
            50.0, 100.0, 100.0, 200.0,
        )
        // Screen mapping adds the client origin and scales to the client size.
        val clientScreen = RectD(1000.0, 200.0, 2100.0, 1300.0) // 1100x1100 client at (1000,200)
        assertRect(
            "cell rect in screen space",
            cellRectScreen(det, 2, 3, 1100, 1100, clientScreen),
            1250.0, 350.0, 1300.0, 400.0,
        )
        assertRect(
            "board rect in screen space",
            imageToScreen(boardRectImage(det), 1100, 1100, clientScreen),
            1100.0, 250.0, 1650.0, 800.0,
        )
        // Same window at 150% DPI: client 1650x1650 on screen.
        val clientScreen150 = RectD(300.0, 100.0, 1950.0, 1750.0)
        assertRect(
            "cell rect in screen space at 150% DPI",
            cellRectScreen(det, 2, 3, 1100, 1100, clientScreen150),
            675.0, 325.0, 750.0, 400.0,
        )
    }

    @Test
    fun signatures() {
        val det = sampleDetection()
        assertEquals("signature stable for same board", boardSignature(det), boardSignature(sampleDetection()))
        val otherRack = sampleDetection().copy(rack = "ABCDEFG")
        assertTrue("signature changes with rack", boardSignature(det) != boardSignature(otherRack))
        val board = sampleDetection().board.toMutableList()
        board[0] = "Q" + board[0].substring(1)
        val otherBoard = sampleDetection().copy(board = board)
        assertTrue("signature changes with board", boardSignature(det) != boardSignature(otherBoard))
        assertEquals("signature empty without a board", "", boardSignature(Detection()))
    }

    @Test
    fun settleTracker() {
        val t = SettleTracker()
        assertFalse("no board, no solve", t.observe(""))
        assertFalse("first sighting is not settled", t.observe("A"))
        assertTrue("second identical frame settles", t.observe("A"))
        assertEquals("pending signature is A", "A", t.pendingSignature())
        assertFalse("pending board is not re-triggered", t.observe("A"))
        t.markHandled()
        assertFalse("handled board is not re-solved", t.observe("A"))
        assertFalse("board lost", t.observe(""))
        assertFalse("same board returning is first sighting again", t.observe("A"))
        assertFalse("handled board stays handled after reappearing", t.observe("A"))
        assertFalse("new board first sighting", t.observe("B"))
        assertTrue("new board settles", t.observe("B"))
        t.markHandled()
        assertFalse("third board first sighting", t.observe("C"))
        assertTrue("third board settles", t.observe("C"))
        assertEquals("pending signature is C", "C", t.pendingSignature())
        t.reset()
        assertFalse("reset clears handled state (first sighting)", t.observe("C"))
        assertTrue("after reset the board settles again", t.observe("C"))
    }

    @Test
    fun blankFrames() {
        assertTrue("empty image is blank", isBlankFrame(RasterImage(0, 0, IntArray(0))))
        assertTrue(
            "all-black frame is blank",
            isBlankFrame(RasterImage(4, 4, IntArray(16) { 0xFF000000.toInt() })),
        )
        assertTrue(
            "transparent-black frame is blank",
            isBlankFrame(RasterImage(4, 4, IntArray(16) { 0 })),
        )
        val withPixel = IntArray(16) { 0xFF000000.toInt() }
        withPixel[7] = 0xFFC86432.toInt() // one warm tile-coloured pixel
        assertFalse("one lit pixel is not blank", isBlankFrame(RasterImage(4, 4, withPixel)))
    }
}
