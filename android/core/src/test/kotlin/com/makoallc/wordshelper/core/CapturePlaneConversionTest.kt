package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/**
 * Live-capture frame conversion (issues #64/#66/#68): the
 * MediaProjection ImageReader on Brandon's S25 delivers its
 * RGBA_8888 planes with the bytes in R, G, B, A order. That is
 * MEASURED, from the issue #66 diagnostic bundle: the raw plane
 * bytes at a yellow rack tile are `ff c1 07 ff` = (255, 193, 7),
 * the game's yellow.
 *
 * History, plainly: issue #64 flipped the conversion to
 * B, G, R, A because a simulation showed a channel swap was
 * sufficient to reproduce the all-EMPTY live rack. Beta.24 (RGBA
 * reading) and beta.25/26 (BGRA reading) then failed identically
 * on the device, and the bundle's raw bytes settled the order
 * directly — the BGRA flip was the wrong direction and is
 * reverted here. The empty rack's discriminating cause was
 * geometric (issue #68: framed rects stored in overlay-view
 * coordinates against capture frames in display coordinates);
 * with correct colours the misplaced rack's warm fraction was
 * 0.32-0.41, still under the 0.5 tile threshold.
 *
 * These tests pin the measured order end to end: a fixture frame
 * encoded as a padded R, G, B, A plane must come back pixel-exact
 * through [RasterImage.fromCapturePlane] and read exactly through
 * the framed rack reader, while the refuted B, G, R, A reading of
 * the same plane reproduces the beta.25/26 all-EMPTY symptom.
 */
class CapturePlaneConversionTest {

    /** Encodes [img] as one image plane in the given byte order, with row padding. */
    private fun encodePlane(img: RasterImage, bgra: Boolean, pad: Int): ByteBuffer {
        val rowStride = img.width * 4 + pad
        val buf = ByteBuffer.allocate(rowStride * img.height)
        val row = ByteArray(rowStride) { 0x55 }
        for (y in 0 until img.height) {
            for (x in 0 until img.width) {
                val p = img.pixels[y * img.width + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val o = x * 4
                if (bgra) {
                    row[o] = b.toByte(); row[o + 1] = g.toByte()
                    row[o + 2] = r.toByte(); row[o + 3] = 0xFF.toByte()
                } else {
                    row[o] = r.toByte(); row[o + 1] = g.toByte()
                    row[o + 2] = b.toByte(); row[o + 3] = 0xFF.toByte()
                }
            }
            buf.position(y * rowStride)
            buf.put(row)
        }
        buf.position(0)
        return buf
    }

    /** The refuted (#64, beta.25/26) interpretation: plane bytes read as B, G, R, A. */
    private fun convertReadingBgra(
        width: Int, height: Int, buffer: ByteBuffer, pixelStride: Int, rowStride: Int,
    ): RasterImage {
        val px = IntArray(width * height)
        val row = ByteArray(rowStride)
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            buffer.get(row, 0, minOf(rowStride, buffer.remaining()))
            for (x in 0 until width) {
                val o = x * pixelStride
                val b = row[o].toInt() and 0xFF
                val g = row[o + 1].toInt() and 0xFF
                val r = row[o + 2].toInt() and 0xFF
                val a = if (pixelStride >= 4) row[o + 3].toInt() and 0xFF else 0xFF
                px[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return RasterImage(width, height, px)
    }

    @Test
    fun capturePlaneByteOrderIsPinnedPerPixel() {
        // Distinct channel values so any swap is visible per pixel.
        val img = RasterImage(
            3, 2,
            intArrayOf(
                0xFF102030.toInt(), 0xFFC86432.toInt(), 0xFF0A14C8.toInt(),
                0xFFFFC907.toInt(), 0xFF78522B.toInt(), 0xFF2B5278.toInt(),
            ),
        )
        for (pad in listOf(0, 4, 64)) {
            val rowStride = img.width * 4 + pad
            val converted = RasterImage.fromCapturePlane(
                img.width, img.height, encodePlane(img, bgra = false, pad = pad), 4, rowStride,
            )
            assertTrue(
                "pad=$pad: RGBA plane converts back to the exact source pixels",
                img.pixels.contentEquals(converted.pixels),
            )
        }
    }

    @Test
    fun measuredTileBytesDecodeToTheGameYellow() {
        // The issue #66 bundle's raw plane bytes at a yellow rack
        // tile: ff c1 07 ff. Read as R, G, B, A that is
        // (255, 193, 7) — the game's yellow, the colour the rack
        // tile-presence key (red - blue > 30) needs to see.
        val rowStride = 4 + 32 // one pixel plus the measured padding class
        val buf = ByteBuffer.allocate(rowStride)
        buf.put(0, 0xFF.toByte()) // R = 255
        buf.put(1, 0xC1.toByte()) // G = 193
        buf.put(2, 0x07.toByte()) // B = 7
        buf.put(3, 0xFF.toByte()) // A = 255
        val img = RasterImage.fromCapturePlane(1, 1, buf, 4, rowStride)
        assertEquals(255, img.red(0, 0))
        assertEquals(193, img.green(0, 0))
        assertEquals(7, img.blue(0, 0))
    }

    @Test
    fun framedRackReadsTilesFromACapturePlane() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        val img = RepoFiles.loadImage(File(dir, "synth-wwf-11.png"))
        // Measured rack rect for this fixture (see FramedDetectTest).
        val rackRect = IntRect(281, 910, 1031, 1012)
        val want = readFramedRack(img, rackRect)
        assertFalse(
            "fixture rack reads tiles directly",
            want.all { it.state == RackSlotState.EMPTY },
        )
        val rowStride = img.width * 4 + 128
        val plane = encodePlane(img, bgra = false, pad = 128)

        // The refuted BGRA interpretation of the same plane
        // reproduces the beta.25/26 device symptom: every slot
        // reads EMPTY on a full, correctly placed rack.
        val swapped = convertReadingBgra(img.width, img.height, plane, 4, rowStride)
        assertTrue(
            "BGRA interpretation reproduces the all-EMPTY live rack",
            readFramedRack(swapped, rackRect).all { it.state == RackSlotState.EMPTY },
        )

        // The measured order: the same plane through
        // fromCapturePlane is the exact source frame, and the rack
        // read matches the direct read slot for slot.
        val converted = RasterImage.fromCapturePlane(img.width, img.height, plane, 4, rowStride)
        assertTrue(
            "converted frame is pixel-identical to the source",
            img.pixels.contentEquals(converted.pixels),
        )
        assertEquals(want, readFramedRack(converted, rackRect))
    }
}
