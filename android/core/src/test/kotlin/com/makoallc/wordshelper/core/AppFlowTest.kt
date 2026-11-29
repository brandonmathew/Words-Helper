package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * App-flow tests (Stage 2, Android): the Kotlin mirror of
 * windows/tests/app_flow_tests.cpp — dictionary counts and membership,
 * profile/dictionary selection by detected game, the fallback paths,
 * and a full detect -> profile -> solve run over every synthetic
 * fixture with each suggested move verified by the independent checker.
 */
class AppFlowTest {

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

    @Test
    fun dictionaryCountsAndMembership() {
        val dicts = loadDicts()
        assertEquals("NWL2023 dictionary word count", 196601, dicts.scrabble.size)
        assertEquals("WWF dictionary word count", 173098, dicts.wwf.size)
        val scrabble = dicts.scrabble.toSet()
        val wwf = dicts.wwf.toSet()
        // Validity spot-checks: words the games accept that ENABLE1
        // missed, and ENABLE1 words the games reject (see
        // shared/DICTIONARY.md for the full measured comparison).
        for (w in listOf("QI", "ZA", "XI", "XU", "ZEN", "TEXTING", "DAUNT", "ZYZZYVA")) {
            assertTrue("NWL2023 contains $w", scrabble.contains(w))
            assertTrue("WWF contains $w", wwf.contains(w))
        }
        // Scrabble-only: NWL2023 has them, WWF famously rejects both.
        for (w in listOf("OK", "EW", "ABDUCTEE")) {
            assertTrue("NWL2023 contains $w", scrabble.contains(w))
            assertFalse("WWF rejects $w", wwf.contains(w))
        }
        // WWF-only: in the game's list, not in NWL2023.
        assertTrue("WWF contains ABRAID", wwf.contains("ABRAID"))
        assertFalse("NWL2023 rejects ABRAID", scrabble.contains("ABRAID"))
        // In ENABLE1 but rejected by both games.
        assertFalse("NWL2023 rejects ABO", scrabble.contains("ABO"))
        assertFalse("WWF rejects ABO", wwf.contains("ABO"))
    }

    @Test
    fun profileSelection() {
        fun det(size: Int, fingerprint: String?): Detection = Detection(
            ok = true,
            size = size,
            fingerprintUsed = fingerprint != null,
            fingerprintName = fingerprint ?: "",
        )
        var p = profileForDetection(det(15, "Standard Scrabble 15x15"))
        assertEquals("scrabble", p.dictionaryId)
        assertFalse(p.assumed)
        p = profileForDetection(det(11, "Words With Friends 11x11"))
        assertEquals("wwf", p.dictionaryId)
        assertFalse(p.assumed)
        p = profileForDetection(det(15, null))
        assertEquals("scrabble", p.dictionaryId)
        assertTrue(p.assumed)
        p = profileForDetection(det(11, null))
        assertEquals("wwf", p.dictionaryId)
        assertTrue(p.assumed)
        p = profileForDetection(det(13, null))
        assertEquals("scrabble", p.dictionaryId)
        assertTrue(p.assumed)

        val dicts = loadDicts()
        assertTrue(dictionaryForProfile(dicts, profileForDetection(det(15, "Standard Scrabble 15x15"))) === dicts.scrabble)
        assertTrue(dictionaryForProfile(dicts, profileForDetection(det(11, "Words With Friends 11x11"))) === dicts.wwf)
    }

    @Test
    fun blankImageIsNoBoard() {
        val blank = RasterImage(64, 64, IntArray(64 * 64))
        val a = analyzeImage(blank, loadDicts())
        assertEquals(AnalysisStatus.NoBoard, a.status)
    }

    @Test
    fun missingListFallsBackFlagged() {
        val dicts = loadDicts()
        val img = RepoFiles.loadImage(
            File(RepoFiles.find("windows/tests/fixtures"), "synth-wwf-11.png")
        )
        val partial = DictionarySet(scrabble = dicts.scrabble) // wwf list missing
        val a = analyzeImage(img, partial)
        assertTrue(a.detection.ok)
        assertEquals("wwf", a.profile?.dictionaryId)
        assertTrue(a.dictionaryFallback)
        assertEquals("scrabble", a.dictionaryId)

        val noDict = analyzeImage(img, DictionarySet())
        assertEquals(AnalysisStatus.NoDictionary, noDict.status)
        assertTrue(noDict.detection.ok)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun fixturesAnalyzeAndVerify() {
        val dicts = loadDicts()
        val dir = RepoFiles.find("windows/tests/fixtures")
        val jsons = dir.listFiles { f -> f.extension == "json" }?.sortedBy { it.name }
        assertTrue("fixtures were found", !jsons.isNullOrEmpty())
        var movesFound = 0
        for (jsonFile in jsons!!) {
            val truth = MiniJson.parse(jsonFile.readText()) as Map<String, Any?>
            val id = truth["id"] as String
            val a = analyzeImage(RepoFiles.loadImage(File(dir, "$id.png")), dicts)
            assertTrue("$id: board located via app flow", a.detection.ok)
            assertEquals("$id: size matches truth", (truth["size"] as Long).toInt(), a.detection.size)
            val boardTruth = (truth["board"] as List<Any?>).map { it as String }
            for (r in 0 until a.detection.size) {
                assertEquals("$id: board row $r matches truth", boardTruth[r], a.detection.board[r])
            }
            assertEquals("$id: rack matches truth", truth["rack"] as String, a.detection.rack)
            // The dictionary used must be the fixture game's own list.
            if (id == "synth-scrabble-15") {
                assertEquals("scrabble", a.dictionaryId)
                assertFalse(a.dictionaryFallback)
            }
            if (id == "synth-wwf-11") {
                assertEquals("wwf", a.dictionaryId)
                assertFalse(a.dictionaryFallback)
            }
            if (a.move != null) {
                movesFound++
                val used = if (a.dictionaryId == "wwf") dicts.wwf else dicts.scrabble
                val p = problemFromDetection(a.detection, a.profile!!, used)
                val err = MoveChecker.verify(p, a.move)
                assertNull("$id: suggested move verifies (${a.move.word} ${a.move.score}): $err", err)
            } else {
                assertTrue(
                    "$id: no move reported honestly (status ${a.status})",
                    a.status == AnalysisStatus.NoMove || a.status == AnalysisStatus.NoRack,
                )
            }
        }
        assertTrue("at least one fixture produced a suggested move", movesFound > 0)
    }
}
