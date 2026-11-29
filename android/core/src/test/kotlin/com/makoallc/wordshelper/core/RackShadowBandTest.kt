package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/**
 * Issue #59: on the big tiles of the current WWF build, a tile's
 * dark base/shadow band under the letter forms a contrast-ink
 * component as large as the letter itself. The letter reader's
 * largest-component pick chose the band (Brandon's full rack read
 * as garbage at ~0.07 confidence on the measured frame), and with
 * the band spanning the whole crop the glyph was lost. This
 * renders a rack in that style — bright tiles with a dark base
 * strip — and requires every letter to survive it.
 */
class RackShadowBandTest {

    private fun renderRack(letters: String): Pair<RasterImage, IntRect> {
        val tile = 180
        val gap = 20
        val left = 25
        val top = 25
        val w = left * 2 + letters.length * tile + (letters.length - 1) * gap
        val h = top * 2 + tile
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(
            RenderingHints.KEY_TEXT_ANTIALIASING,
            RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
        )
        g.color = Color(238, 238, 238)
        g.fillRect(0, 0, w, h)
        val face = Color(250, 200, 60)
        val base = Color(58, 62, 74)
        val ink = Color(62, 42, 22)
        val letterFont = Font("SansSerif", Font.BOLD, 100)
        val digitFont = Font("SansSerif", Font.BOLD, 30)
        for (i in letters.indices) {
            val x = left + i * (tile + gap)
            // Tile face, then its dark base/plinth across the
            // bottom ~27% — the band that must not win.
            g.color = face
            g.fillRoundRect(x, top, tile, tile, 18, 18)
            g.color = base
            g.fillRoundRect(x, top + 132, tile, 48, 18, 18)
            g.color = face
            g.fillRect(x, top + 132, tile, 10)
            // Letter centred in the face above the base.
            g.color = ink
            g.font = letterFont
            val ch = letters[i].toString()
            val fm = g.fontMetrics
            val tx = x + (tile - fm.stringWidth(ch)) / 2
            val ty = top + (140 - fm.height) / 2 + fm.ascent
            g.drawString(ch, tx, ty)
            g.font = digitFont
            g.drawString("1", x + tile - 34, top + 34)
        }
        g.dispose()
        val px = IntArray(w * h)
        img.getRGB(0, 0, w, h, px, 0, w)
        // The framed rect a user draws around the whole rack row:
        // a small margin around the tiles on every side.
        return RasterImage(w, h, px) to IntRect(15, 15, w - 15, h - 15)
    }

    @Test
    fun rackWithBaseBandReadsEveryLetter() {
        val (img, rect) = renderRack("ESIMOUE")
        val slots = readFramedRack(img, rect)
        assertEquals(
            "all seven slots read as letters",
            List(7) { RackSlotState.LETTER },
            slots.map { it.state },
        )
        assertEquals("ESIMOUE", rackStrings(slots).second)
    }
}
