package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Manual-framing tests (issue #50): the framed entry point
 * (detectFramed / readFramedRack / analyzeFramed) run over the
 * synthetic fixtures with their ground-truth board rectangles and
 * with rack rectangles measured off the rendered frames (the union
 * of the seven rack tiles). The framed path must read exactly what
 * the automatic path reads on the cells the image shows — except
 * that bonuses under tiles are NOT completed from a fingerprint
 * (cross-check only), so bonus checks use "visible" semantics for
 * every fixture: uncovered cells exact, covered cells no bonus.
 *
 * Rack rectangles by fixture id (measured: warm-tile scan of the
 * rendered PNGs, union of the seven tile boxes):
 *   synth-wwf-11            [281, 910, 1031, 1012]
 *   synth-wwf-13-random     [146, 945, 798, 1033]
 *   synth-scrabble-15       [174, 880, 609, 937]
 *   synth-scrabble-15-chrome [425, 1102, 1007, 1180]
 *   synth-scrabble-15-heldout [355, 795, 734, 844]
 *   synth-dark-9-random     [216, 732, 798, 810]
 */
class FramedDetectTest {

    private fun rackRectFor(id: String): IntRect = when (id) {
        "synth-wwf-11" -> IntRect(281, 910, 1031, 1012)
        "synth-wwf-13-random" -> IntRect(146, 945, 798, 1033)
        "synth-scrabble-15" -> IntRect(174, 880, 609, 937)
        "synth-scrabble-15-chrome" -> IntRect(425, 1102, 1007, 1180)
        "synth-scrabble-15-heldout" -> IntRect(355, 795, 734, 844)
        "synth-dark-9-random" -> IntRect(216, 732, 798, 810)
        else -> throw AssertionError("no measured rack rect for $id")
    }

    private fun bonusFromName(t: String): Bonus = when (t) {
        "DL" -> Bonus.DL
        "TL" -> Bonus.TL
        "DW" -> Bonus.DW
        "TW" -> Bonus.TW
        else -> Bonus.NONE
    }

    private fun loadDicts(): DictionarySet {
        val (scrabble, serr) = parseDictionaryText(
            RepoFiles.find("shared/dictionary/nwl2023.txt").readText()
        )
        assertNull("scrabble dictionary parses: $serr", serr)
        val (wwf, werr) = parseDictionaryText(
            RepoFiles.find("shared/dictionary/wwf.txt").readText()
        )
        assertNull("wwf dictionary parses: $werr", werr)
        return DictionarySet(scrabble = scrabble, wwf = wwf)
    }

    @Suppress("UNCHECKED_CAST")
    private fun runFixture(jsonFile: File) {
        val truth = MiniJson.parse(jsonFile.readText()) as Map<String, Any?>
        val id = truth["id"] as String
        val img = RepoFiles.loadImage(File(jsonFile.parentFile, "$id.png"))
        val n = (truth["size"] as Long).toInt()
        val rect = truth["rect"] as List<Any?>
        val boardRect = IntRect(
            (rect[0] as Long).toInt(), (rect[1] as Long).toInt(),
            (rect[2] as Long).toInt(), (rect[3] as Long).toInt(),
        )
        val d = detectFramed(img, boardRect, n, rackRectFor(id))
        assertTrue("$id: framed detection succeeds", d.ok)
        assertEquals("$id: size", n, d.size)
        assertEquals(
            "$id: rect is the framed rect",
            listOf(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom),
            listOf(d.left, d.top, d.right, d.bottom),
        )
        val start = truth["start"] as List<Any?>
        assertEquals("$id: start row", (start[0] as Long).toInt(), d.startRow)
        assertEquals("$id: start col", (start[1] as Long).toInt(), d.startCol)
        val boardTruth = (truth["board"] as List<Any?>).map { it as String }
        for (r in 0 until n) {
            assertEquals("$id: board row $r", boardTruth[r], d.board[r])
        }
        // Rack: the fixture's rackDisplay uses '?' for a slot with no
        // letter; in the framed three-state model that slot is a
        // rendered tile body with no glyph, i.e. a BLANK — which also
        // displays as '?' but additionally joins the solver rack as a
        // wildcard. Letters must match exactly either way.
        val truthDisplay = truth["rackDisplay"] as String
        assertEquals("$id: rack slots", truthDisplay, d.rackDisplay)
        val wantRack = buildString {
            for ((i, ch) in truthDisplay.withIndex()) {
                if (ch == '?') append('?') else append(ch)
            }
        }
        assertEquals("$id: rack letters + blanks", wantRack, d.rack)
        // No cell may carry a fingerprint-sourced bonus in framed mode.
        for (r in 0 until n) {
            for (c in 0 until n) {
                assertTrue(
                    "$id: bonus ($r,$c) not fingerprint-sourced",
                    d.bonusSource[r][c] != BonusSource.FINGERPRINT,
                )
            }
        }
        val want = Array(n) { Array(n) { Bonus.NONE } }
        (truth["bonuses"] as? List<Map<String, Any?>>)?.forEach { b ->
            val r = (b["row"] as Long).toInt()
            val c = (b["col"] as Long).toInt()
            want[r][c] = bonusFromName(b["type"] as String)
        }
        for (r in 0 until n) {
            for (c in 0 until n) {
                val covered = boardTruth[r][c] != '.'
                if (covered) {
                    assertEquals(
                        "$id: bonus ($r,$c): covered cell reported a bonus",
                        Bonus.NONE, d.bonuses[r][c],
                    )
                } else {
                    assertEquals("$id: bonus ($r,$c)", want[r][c], d.bonuses[r][c])
                }
            }
        }
    }

    @Test
    fun framedFixtures() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        val jsons = dir.listFiles { f -> f.extension == "json" }?.sortedBy { it.name }
        assertTrue("fixtures were found", !jsons.isNullOrEmpty())
        for (j in jsons!!) runFixture(j)
    }

    @Test
    fun rackSlotStates() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        // All seven slots hold letter tiles.
        val wwf11 = RepoFiles.loadImage(File(dir, "synth-wwf-11.png"))
        val slots = readFramedRack(wwf11, rackRectFor("synth-wwf-11"))
        assertEquals(7, slots.size)
        assertTrue(
            "synth-wwf-11: all slots LETTER",
            slots.all { it.state == RackSlotState.LETTER },
        )
        assertEquals("KOUDTIA", rackStrings(slots).first)

        // synth-wwf-13-random renders its 7th slot as a tile body with
        // no glyph: a BLANK (tile present), not an empty slot.
        val wwf13 = RepoFiles.loadImage(File(dir, "synth-wwf-13-random.png"))
        val slots13 = readFramedRack(wwf13, rackRectFor("synth-wwf-13-random"))
        assertEquals(
            "synth-wwf-13: slot states",
            listOf(
                RackSlotState.LETTER, RackSlotState.LETTER, RackSlotState.LETTER,
                RackSlotState.LETTER, RackSlotState.LETTER, RackSlotState.LETTER,
                RackSlotState.BLANK,
            ),
            slots13.map { it.state },
        )
        assertEquals("EANBOT?" to "EANBOT?", rackStrings(slots13))

        // A rack rectangle shifted one slot left puts plain background
        // in slot 0: an EMPTY slot (no tile), contributing nothing.
        val shifted = IntRect(174, 910, 924, 1012)
        val shiftedSlots = readFramedRack(wwf11, shifted)
        assertEquals(RackSlotState.EMPTY, shiftedSlots[0].state)
        assertEquals("KOUDTI" to "·KOUDTI", rackStrings(shiftedSlots))
    }

    @Test
    fun framedAnalysisSolvesAndVerifies() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        val img = RepoFiles.loadImage(File(dir, "synth-wwf-11.png"))
        val a = analyzeFramed(
            img, IntRect(281, 203, 941, 863), 11,
            rackRectFor("synth-wwf-11"), loadDicts(),
        )
        assertEquals(AnalysisStatus.Ok, a.status)
        assertEquals("Words With Friends", a.profile?.name)
        assertFalse("profile comes from the picked size, not an assumption", a.profile!!.assumed)
        val mv = a.move
        assertNotNull("a best move exists", mv)
        val problem = problemFromDetection(a.detection, a.profile!!, loadDicts().wwf)
        assertNull("move verifies: ${mv!!.word}", MoveChecker.verify(problem, mv))
    }

    @Test
    fun noRackIsHonest() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        val img = RepoFiles.loadImage(File(dir, "synth-wwf-11.png"))
        val boardRect = IntRect(281, 203, 941, 863)
        // The user chose "No rack": no rack is read, and the result
        // says so instead of inventing letters.
        val a = analyzeFramed(img, boardRect, 11, null, loadDicts())
        assertEquals(AnalysisStatus.NoRack, a.status)
        assertEquals("", a.detection.rack)
        assertTrue(
            "message says no rack found: ${a.message}",
            a.message.contains("No rack found"),
        )
        // Framing an area with no tiles in it reads seven EMPTY slots
        // and the same honest result.
        val blankArea = IntRect(174, 910, 924, 1012)
        val d = detectFramed(img, boardRect, 11, blankArea)
        assertTrue(d.ok)
        assertEquals("·KOUDTI", d.rackDisplay) // slot 0 empty, rest shifted letters
        val empty = detectFramed(img, boardRect, 11, IntRect(281, 40, 1031, 140))
        assertTrue(empty.ok)
        assertEquals("", empty.rack)
        assertEquals("·······", empty.rackDisplay)
    }

    @Test
    fun invalidFramingFailsCleanly() {
        val dir = RepoFiles.find("windows/tests/fixtures")
        val img = RepoFiles.loadImage(File(dir, "synth-wwf-11.png"))
        assertFalse(detectFramed(img, IntRect(-5, 0, 500, 500), 11, null).ok)
        assertFalse(detectFramed(img, IntRect(0, 0, 5000, 500), 11, null).ok)
        assertFalse(detectFramed(img, IntRect(0, 0, 50, 50), 11, null).ok)
        assertFalse(detectFramed(img, IntRect(281, 203, 941, 863), 3, null).ok)
        val a = analyzeFramed(img, IntRect(0, 0, 50, 50), 11, null, loadDicts())
        assertEquals(AnalysisStatus.NoBoard, a.status)
    }

    @Test
    fun profileForSizePicksTheGame() {
        assertEquals("Words With Friends", profileForSize(11).name)
        assertEquals(35, profileForSize(11).bingoBonus)
        assertFalse(profileForSize(11).assumed)
        assertEquals("Scrabble", profileForSize(15).name)
        assertEquals(50, profileForSize(15).bingoBonus)
        assertFalse(profileForSize(15).assumed)
    }
}
