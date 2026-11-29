package com.makoallc.wordshelper.core

/**
 * A decoded raster image: [width] x [height] pixels in row-major order,
 * one packed ARGB int per pixel (alpha in bits 24-31, then R, G, B) —
 * the same layout Android's Bitmap.getPixels produces, so the app can
 * hand frames and screenshots over without a conversion pass. The
 * detector only reads the R/G/B channels.
 */
class RasterImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width >= 0 && height >= 0) { "negative image size" }
        require(pixels.size == width * height) { "pixel count does not match size" }
    }

    fun red(x: Int, y: Int): Int = (pixels[y * width + x] shr 16) and 0xFF
    fun green(x: Int, y: Int): Int = (pixels[y * width + x] shr 8) and 0xFF
    fun blue(x: Int, y: Int): Int = pixels[y * width + x] and 0xFF

    companion object {
        /**
         * Converts one captured frame's image plane (the Android
         * ImageReader plane behind a MediaProjection) to a raster.
         * The reader is created for PixelFormat.RGBA_8888 and the
         * delivered plane bytes are in R, G, B, A order — measured
         * on the device, not inferred (issue #66's diagnostic
         * bundle, 2026-11-28): the raw plane bytes at a yellow rack
         * tile are `ff c1 07 ff` = (255, 193, 7), the game's yellow,
         * which only an R, G, B, A reading produces.
         *
         * History, plainly: issue #64 flipped this conversion to
         * B, G, R, A on the strength of a simulation that showed a
         * channel swap was *sufficient* to reproduce the all-EMPTY
         * live rack; the device measurement in issue #66 refuted
         * it (beta.24's RGBA reading and beta.25/26's BGRA reading
         * failed identically on-device, and the bundle's raw bytes
         * settle the order directly). The empty live rack's actual
         * cause was geometric — the framed rects were stored in
         * overlay-view coordinates against capture frames in
         * display coordinates (issue #68) — and with correct
         * colours the misplaced rack still read EMPTY (warm
         * fraction 0.32-0.41 < 0.5 in the bundle report), which is
         * why neither channel order ever worked live. The byte
         * order is pinned per-pixel in CapturePlaneConversionTest,
         * including the measured `ff c1 07 ff` pattern.
         * [pixelStride] / [rowStride] are the plane's own values;
         * row padding is skipped, never read as pixels.
         */
        fun fromCapturePlane(
            width: Int,
            height: Int,
            buffer: java.nio.ByteBuffer,
            pixelStride: Int,
            rowStride: Int,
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

        /** Builds a raster from separate R/G/B byte planes (row-major). */
        fun fromRgb(width: Int, height: Int, rgb: ByteArray): RasterImage {
            require(rgb.size == width * height * 3) { "rgb plane size mismatch" }
            val px = IntArray(width * height)
            for (i in px.indices) {
                val r = rgb[i * 3].toInt() and 0xFF
                val g = rgb[i * 3 + 1].toInt() and 0xFF
                val b = rgb[i * 3 + 2].toInt() and 0xFF
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return RasterImage(width, height, px)
        }
    }
}
