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
