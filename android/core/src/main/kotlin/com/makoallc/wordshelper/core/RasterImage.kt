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
         * The reader is created for PixelFormat.RGBA_8888, but on
         * Brandon's S25 the delivered plane bytes are in B, G, R, A
         * order (issue #64, measured): interpreting them as
         * R, G, B, A swapped red and blue for the whole live path,
         * and because the detector's rack tile-presence key is
         * red-minus-blue ("warm"), every live rack slot read as
         * EMPTY on a full rack while the same frames read exactly
         * through the screenshot path (which never uses this
         * conversion). The harness reproduction is pinned in
         * CapturePlaneConversionTest: this byte order over the
         * measured frames is what makes the live read exact.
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
                    val b = row[o].toInt() and 0xFF
                    val g = row[o + 1].toInt() and 0xFF
                    val r = row[o + 2].toInt() and 0xFF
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
