package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live-read diagnostics (issue #66): the measurements must describe
 * the exact crop the rack reader tests, under both channel
 * interpretations of the same pixels. These fixtures are flat
 * synthetic racks — warm yellow tiles on a cool background — where
 * every number is known by construction, including the
 * channel-swapped copy whose stored pixels flip which warm
 * fraction is high while the tile-present verdict follows the
 * stored channels (that asymmetry is the whole point of recording
 * both numbers from a real device frame).
 */
class LiveDiagnosticsTest {

    private val rackRect = IntRect(0, 40, 700, 140)

    /** Seven warm tiles (250, 200, 60) on a cool tray (40, 60, 90). */
    private fun rackImage(swapped: Boolean): RasterImage {
        val w = 700
        val h = 200
        val px = IntArray(w * h)
        fun pack(r: Int, g: Int, b: Int) =
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        val tray = pack(40, 60, 90)
        val face = if (swapped) pack(60, 200, 250) else pack(250, 200, 60)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inRack = y in rackRect.top until rackRect.bottom
                px[y * w + x] = if (inRack) face else tray
            }
        }
        return RasterImage(w, h, px)
    }

    @Test
    fun warmRackMeasuresWarmUnderStoredChannels() {
        val diags = rackSlotDiagnostics(rackImage(swapped = false), rackRect)
        assertEquals(7, diags.size)
        for (d in diags) {
            assertEquals(250.0, d.meanR, 0.001)
            assertEquals(200.0, d.meanG, 0.001)
            assertEquals(60.0, d.meanB, 0.001)
            assertEquals(1.0, d.warmFraction, 0.001)
            assertEquals(0.0, d.warmFractionSwapped, 0.001)
            assertTrue("slot ${d.index} must read tile-present", d.tilePresent)
            // A blank-faced warm tile: present, no letter.
            assertEquals(RackSlotState.BLANK, d.slot.state)
        }
    }

    @Test
    fun swappedPixelsFlipBothWarmFractionsAndTheVerdict() {
        val diags = rackSlotDiagnostics(rackImage(swapped = true), rackRect)
        for (d in diags) {
            assertEquals(0.0, d.warmFraction, 0.001)
            assertEquals(1.0, d.warmFractionSwapped, 0.001)
            assertFalse("slot ${d.index} must read no-tile", d.tilePresent)
            assertEquals(RackSlotState.EMPTY, d.slot.state)
        }
    }

    @Test
    fun slotCropMatchesTheReadersGeometry() {
        val img = rackImage(swapped = false)
        // Slot 0 of a 700-wide, 100-tall rack at y=40: slot width
        // 100, inset 10% horizontally (10 px) and 14% vertically
        // (14 px) — the reader's own numbers.
        assertEquals(IntRect(10, 54, 90, 126), rackSlotCrop(img, rackRect, 0))
        assertEquals(IntRect(610, 54, 690, 126), rackSlotCrop(img, rackRect, 6))
    }

    @Test
    fun reportStatesTheFrameRectsPlaneAndBothWarmFractions() {
        val img = rackImage(swapped = false)
        val det = Detection(
            ok = true,
            fingerprintAgree = 30,
            fingerprintDisagree = 0,
            board = List(11) { "..........." },
            rackDisplay = "???????",
        )
        val plane = CapturePlaneFacts(
            imageWidth = 700,
            imageHeight = 200,
            pixelStride = 4,
            rowStride = 2816,
            bufferCapacity = 563200,
            rackRowSamples = listOf(40 to "fa c8 3c ff"),
            slotCenterBytes = listOf("fa c8 3c ff"),
        )
        val report = LiveReadDiagnostic(
            timestampMillis = 0,
            appVersion = "1.0.0-beta.26 (code 85)",
            device = "samsung SM-S938B",
            androidVersion = "Android 15 (SDK 35)",
            frameWidth = img.width,
            frameHeight = img.height,
            boardRect = IntRect(0, 0, 100, 100),
            boardSize = 11,
            rackRect = rackRect,
            detection = det,
            slots = rackSlotDiagnostics(img, rackRect),
            plane = plane,
        ).format()
        assertTrue(report.contains("Frame: 700 x 200"))
        assertTrue(report.contains("fingerprint agree=30 disagree=0"))
        assertTrue(report.contains("pixelStride=4"))
        assertTrue(report.contains("rowStride=2816"))
        assertTrue(report.contains("fa c8 3c ff"))
        assertTrue(report.contains("warm fraction"))
        assertTrue(report.contains("with red/blue swapped"))
        assertTrue(report.contains("tile present (warm >= 0.5): true"))
    }
}
