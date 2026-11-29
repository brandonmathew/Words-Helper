package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/**
 * Live-capture frame conversion (issue #64): the MediaProjection
 * ImageReader on Brandon's S25 delivers its RGBA_8888 planes with
 * the bytes in B, G, R, A order. The pre-fix conversion read them
 * as R, G, B, A, which swapped red and blue for every live frame;
 * the detector's rack tile-presence key is red-minus-blue, so all
 * seven rack slots read EMPTY on a full rack while the screenshot
 * path (Bitmap pixels, no conversion) read the same rack exactly.
 *
 * These tests pin the byte order end to end: a fixture frame is
 * encoded into a padded B, G, R, A plane exactly as the device
 * delivers it, and [RasterImage.fromCapturePlane] must reproduce
 * the source pixels exactly and let the framed rack read see the
 * tiles. The pre-fix interpretation of the same plane is run
 * alongside to show it reproducing the all-EMPTY failure.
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

    /** The pre-fix (#64) interpretation: plane bytes read as R, G, B, A. */
    private fun convertReadingRgba(
        width: Int, height: Int, buffer: ByteBuffer, pixelStride: Int, rowStride: Int,
    ): RasterImage {
        val px = IntArray(width * height)
        val row = ByteArray(rowStride)
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            buffer.get(row, 0, minOf(rowStride, buffer.remaining()))
            for (x in 0 until width) {
                val o = x * pixelStride
                val r = row[o].toInt() and 0xFF
                val g = row[o + 1].toInt() and 0xFF
                val b = row[o + 2].toInt() and 0xFF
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
                img.width, img.height, encodePlane(img, bgra = true, pad = pad), 4, rowStride,
            )
            assertTrue(
                "pad=$pad: BGRA plane converts back to the exact source pixels",
                img.pixels.contentEquals(converted.pixels),
            )
        }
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
        val plane = encodePlane(img, bgra = true, pad = 128)

        // The device symptom, reproduced: the pre-fix interpretation
        // of the same plane makes every slot read EMPTY.
        val swapped = convertReadingRgba(img.width, img.height, plane, 4, rowStride)
        assertTrue(
            "pre-fix interpretation reproduces the all-EMPTY live rack",
            readFramedRack(swapped, rackRect).all { it.state == RackSlotState.EMPTY },
        )

        // The fix: the same plane through fromCapturePlane is the
        // exact source frame, and the rack read matches the direct
        // read slot for slot.
        val converted = RasterImage.fromCapturePlane(img.width, img.height, plane, 4, rowStride)
        assertTrue(
            "converted frame is pixel-identical to the source",
            img.pixels.contentEquals(converted.pixels),
        )
        assertEquals(want, readFramedRack(converted, rackRect))
    }
}
