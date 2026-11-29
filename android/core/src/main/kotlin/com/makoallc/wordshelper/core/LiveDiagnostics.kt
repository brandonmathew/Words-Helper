package com.makoallc.wordshelper.core

import java.time.Instant

/**
 * Live-read diagnostics (issue #66): measurement only, no detection
 * behaviour. Beta.24 (capture plane read as R,G,B,A) and beta.25
 * (read as B,G,R,A) both failed on Brandon's S25 with the identical
 * symptom — every live rack slot EMPTY — so a channel-order swap
 * cannot be the whole story, and the #64 simulation never measured
 * the device's actual plane. This file computes, from the very
 * raster the live reader used, the numbers a diagnosis needs:
 *
 *  - per rack slot: the mean R/G/B of the exact crop the reader
 *    tests, the warm fraction (share of pixels passing the tile
 *    key: red − blue > 30 and red > 120) under the raster's stored
 *    channel interpretation AND under the red/blue-swapped
 *    interpretation of the same pixels, the tile-present verdict,
 *    and the shipped reader's own slot result for that slot;
 *  - the board facts of the same read (fingerprint agreement and
 *    tile count from the same frame);
 *  - the capture plane's own facts (strides, buffer size, raw
 *    bytes at the rack), captured by the app at conversion time.
 *
 * Everything here is Android-free and unit-tested; the app module
 * only supplies the plane facts, saves the bundle, and shows it.
 */

/**
 * The ImageReader plane facts for one captured frame, recorded by
 * the app at conversion time (the plane is gone by the time the
 * frame is read). [rackRowSamples] holds (row, hex) pairs: the
 * first [SAMPLE_BYTES] raw plane bytes of selected rack rows,
 * starting at the rack rectangle's left edge. [slotCenterBytes]
 * holds, per rack slot, the hex of the raw plane bytes at the
 * slot's centre pixel. Empty when the frame had no rack framed.
 */
data class CapturePlaneFacts(
    val imageWidth: Int,
    val imageHeight: Int,
    val pixelStride: Int,
    val rowStride: Int,
    val bufferCapacity: Int,
    val rackRowSamples: List<Pair<Int, String>> = emptyList(),
    val slotCenterBytes: List<String> = emptyList(),
) {
    companion object {
        const val SAMPLE_BYTES = 16
    }
}

/** Per-slot measurements over the exact crop the rack reader tests. */
data class RackSlotDiagnostic(
    val index: Int,
    /** The crop the reader tested for this slot, in frame pixels. */
    val crop: IntRect,
    val meanR: Double,
    val meanG: Double,
    val meanB: Double,
    /**
     * Share of crop pixels passing the tile key (red − blue > 30,
     * red > 120) with the raster's channels as stored — the number
     * the shipped tile-presence test effectively thresholds at 0.5.
     */
    val warmFraction: Double,
    /**
     * The same share computed from the same pixels with red and
     * blue exchanged. If the stored interpretation were the wrong
     * one of the two, this is the number the reader would have
     * needed to see.
     */
    val warmFractionSwapped: Double,
    /** The shipped tile-presence verdict (warmFraction >= 0.5). */
    val tilePresent: Boolean,
    /** The shipped reader's result for this slot. */
    val slot: RackSlot,
)

/**
 * The slot crop bounds the rack reader uses for slot [i] of
 * [rect] — kept in step with readRackSlotsF in Detect.kt: the slot
 * strip inset 10% horizontally and 14% vertically, clamped to the
 * image exactly as the reader's crop clamps.
 */
fun rackSlotCrop(img: RasterImage, rect: IntRect, i: Int): IntRect {
    val slotW = (rect.right - rect.left) / 7.0
    val slotH = (rect.bottom - rect.top).toDouble()
    val x0 = rect.left + slotW * i
    val x1 = rect.left + slotW * (i + 1)
    val cx0 = maxOf(0, (x0 + slotW * 0.10).toInt())
    val cy0 = maxOf(0, (rect.top + slotH * 0.14).toInt())
    val cx1 = minOf(img.width, (x1 - slotW * 0.10).toInt())
    val cy1 = minOf(img.height, (rect.bottom - slotH * 0.14).toInt())
    return IntRect(cx0, cy0, maxOf(cx0, cx1), maxOf(cy0, cy1))
}

/**
 * Measures the seven slots of [rackRect] in [img] and pairs each
 * with the shipped reader's own result ([readFramedRack] on the
 * same raster), so the report shows what the reader decided next
 * to the raw numbers it decided from.
 */
fun rackSlotDiagnostics(img: RasterImage, rackRect: IntRect): List<RackSlotDiagnostic> {
    val slots = readFramedRack(img, rackRect)
    return (0 until 7).map { i ->
        val crop = rackSlotCrop(img, rackRect, i)
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var warm = 0
        var warmSwapped = 0
        var n = 0
        for (y in crop.top until crop.bottom) {
            for (x in crop.left until crop.right) {
                val r = img.red(x, y)
                val g = img.green(x, y)
                val b = img.blue(x, y)
                sr += r
                sg += g
                sb += b
                if (r - b > 30 && r > 120) warm++
                if (b - r > 30 && b > 120) warmSwapped++
                n++
            }
        }
        val warmFraction = if (n > 0) warm.toDouble() / n else 0.0
        RackSlotDiagnostic(
            index = i,
            crop = crop,
            meanR = if (n > 0) sr / n else 0.0,
            meanG = if (n > 0) sg / n else 0.0,
            meanB = if (n > 0) sb / n else 0.0,
            warmFraction = warmFraction,
            warmFractionSwapped = if (n > 0) warmSwapped.toDouble() / n else 0.0,
            tilePresent = warmFraction >= 0.5,
            slot = slots[i],
        )
    }
}

/** Everything the live-read report states, gathered from one framed read. */
data class LiveReadDiagnostic(
    val timestampMillis: Long,
    /** e.g. "1.0.0-beta.26 (code 85)". */
    val appVersion: String,
    val device: String,
    val androidVersion: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val boardRect: IntRect,
    val boardSize: Int,
    val rackRect: IntRect,
    /** The board read of the same frame (fingerprint + tile count). */
    val detection: Detection,
    val slots: List<RackSlotDiagnostic>,
    /** Plane facts for the same frame, or null when unavailable. */
    val plane: CapturePlaneFacts?,
    /**
     * The framing overlay's measured on-screen origin at Confirm
     * (issue #68): the rects above are display coordinates, and
     * the overlay view's own coordinates are offset by this
     * origin. Null when the build/session did not record it.
     */
    val framingOriginX: Int? = null,
    val framingOriginY: Int? = null,
    /** The framing overlay view's size at Confirm, when recorded. */
    val framingViewWidth: Int? = null,
    val framingViewHeight: Int? = null,
    /**
     * The suggestion overlay's measured on-screen origin (issue
     * #70): the drawing compensates by the value it measures at
     * draw time, and this records the freshest value the service
     * held when the bundle was saved, so a bundle shows which
     * placement the drawing believed in. Null when not recorded.
     */
    val suggestionOriginX: Int? = null,
    val suggestionOriginY: Int? = null,
    /** The suggestion overlay view's size, when recorded. */
    val suggestionViewWidth: Int? = null,
    val suggestionViewHeight: Int? = null,
) {
    /** The plain-text report saved in the bundle and shown to the user. */
    fun format(): String = buildString {
        append("Words Helper live-read diagnostic (issue #66)\n")
        append("Saved on every live framed read: the pixels and numbers the read decided from.\n")
        append("When: ").append(Instant.ofEpochMilli(timestampMillis).toString())
        append(" (").append(timestampMillis).append(")\n")
        append("App: ").append(appVersion).append('\n')
        append("Device: ").append(device).append('\n')
        append("Android: ").append(androidVersion).append('\n')
        append('\n')
        append("Frame: ").append(frameWidth).append(" x ").append(frameHeight)
        append(" (the converted raster the reader used)\n")
        append("Board rect: ").append(fmtRect(boardRect)).append("  size ")
        append(boardSize).append('\n')
        append("Rack rect: ").append(fmtRect(rackRect)).append('\n')
        if (framingOriginX != null && framingOriginY != null) {
            append("Framing overlay origin on screen: (")
            append(framingOriginX).append(", ").append(framingOriginY).append(")")
            if (framingViewWidth != null && framingViewHeight != null) {
                append(", view ").append(framingViewWidth)
                append(" x ").append(framingViewHeight)
            }
            append(" — the rects above are display coordinates; the overlay")
            append(" view's own coordinates are offset by this origin (issue #68)\n")
        }
        if (suggestionOriginX != null && suggestionOriginY != null) {
            append("Suggestion overlay origin on screen: (")
            append(suggestionOriginX).append(", ").append(suggestionOriginY).append(")")
            if (suggestionViewWidth != null && suggestionViewHeight != null) {
                append(", view ").append(suggestionViewWidth)
                append(" x ").append(suggestionViewHeight)
            }
            append(" — the suggestion drawing compensates by the origin it")
            append(" measures at draw time (issue #70)\n")
        }
        append('\n')
        val det = detection
        val tiles = det.board.sumOf { row -> row.count { it != '.' } }
        append("Board read from this frame: ok=").append(det.ok)
        append(", tiles=").append(tiles)
        append(", fingerprint agree=").append(det.fingerprintAgree)
        append(" disagree=").append(det.fingerprintDisagree).append('\n')
        append("Rack as read: '").append(det.rackDisplay).append("'\n")
        append('\n')
        val p = plane
        if (p == null) {
            append("Capture plane facts: unavailable for this frame\n")
        } else {
            append("Capture plane: image ").append(p.imageWidth).append(" x ")
            append(p.imageHeight)
            append(", pixelStride=").append(p.pixelStride)
            append(", rowStride=").append(p.rowStride)
            append(" (width*pixelStride=").append(p.imageWidth * p.pixelStride).append(")")
            append(", bufferCapacity=").append(p.bufferCapacity).append('\n')
            for ((row, hex) in p.rackRowSamples) {
                append("  raw plane bytes at rack row ").append(row)
                append(" (from the rack's left edge): ").append(hex).append('\n')
            }
            p.slotCenterBytes.forEachIndexed { i, hex ->
                append("  raw plane bytes at slot ").append(i + 1)
                append(" centre: ").append(hex).append('\n')
            }
        }
        append('\n')
        append("Rack slots (crop = the exact pixels the tile test reads):\n")
        for (s in slots) {
            append("Slot ").append(s.index + 1).append(": crop ")
            append(fmtRect(s.crop)).append('\n')
            append("  mean R/G/B: ")
            append(fmt(s.meanR)).append(" / ").append(fmt(s.meanG)).append(" / ")
            append(fmt(s.meanB)).append('\n')
            append("  warm fraction (red-blue>30, red>120): ")
            append(fmt(s.warmFraction))
            append("  | with red/blue swapped: ").append(fmt(s.warmFractionSwapped))
            append('\n')
            append("  tile present (warm >= 0.5): ").append(s.tilePresent)
            append("  | reader result: ").append(
                when (s.slot.state) {
                    RackSlotState.LETTER ->
                        "LETTER ${s.slot.letter} (confidence ${fmt(s.slot.confidence.toDouble())})"
                    RackSlotState.BLANK -> "BLANK (tile, no letter)"
                    RackSlotState.EMPTY -> "EMPTY"
                },
            ).append('\n')
        }
        append('\n')
        append("Saved with this report: the board crop and rack crop of the\n")
        append("converted frame, lossless PNG at native resolution.\n")
    }

    private fun fmt(v: Double): String = String.format("%.3f", v)

    private fun fmtRect(r: IntRect): String =
        "(${r.left},${r.top})-(${r.right},${r.bottom})"
}
