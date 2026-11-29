package com.makoallc.wordshelper.core

import java.io.File
import javax.imageio.ImageIO

/** Locates files inside the repo checkout from a test working directory. */
object RepoFiles {
    /** Walks up from the working directory until [relative] exists. */
    fun find(relative: String): File {
        var dir: File? = File("").absoluteFile
        repeat(10) {
            val d = dir ?: return@repeat
            val cand = File(d, relative)
            if (cand.exists()) return cand
            dir = d.parentFile
        }
        throw AssertionError("could not locate $relative")
    }

    /** Decodes a PNG/JPEG file into a [RasterImage] (test-side decoding). */
    fun loadImage(file: File): RasterImage {
        val img = ImageIO.read(file) ?: throw AssertionError("cannot decode $file")
        val w = img.width
        val h = img.height
        val px = img.getRGB(0, 0, w, h, null, 0, w)
        return RasterImage(w, h, px)
    }
}
