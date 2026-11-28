package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Runs shared/vectors.json exactly like the C++ test runner:
 *  - vectors with "expected": exact equality, including null;
 *  - vectors with "assertLegalityAndAgreement": the returned move is
 *    verified by the independent checker, and must equal the C++
 *    core's verified reference result for the same vector (the
 *    cross-core agreement proof; reference values were produced by
 *    windows/tests/solver_tests.cpp and are pinned below).
 */
class SolverVectorTest {

    companion object {
        /** C++ reference results: id -> "<word> <score> <direction> <startRow,startCol>". */
        val cppReference = mapOf(
            "real-wwf-empty-11x11" to "BEAN 8 across 5,2",
            "real-wwf-midgame-11x11" to "OAK 18 across 9,5",
            "real-playscrabble-daunt-15x15" to "POKED 13 down 3,6",
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadVectors(): List<Map<String, Any?>> {
        var dir: File? = File("").absoluteFile
        var path: File? = null
        repeat(8) {
            val d = dir ?: return@repeat
            val cand = File(d, "shared/vectors.json")
            if (cand.isFile) {
                path = cand
                return@repeat
            }
            dir = d.parentFile
        }
        val file = path ?: throw AssertionError("could not locate shared/vectors.json")
        val root = MiniJson.parse(file.readText()) as Map<String, Any?>
        return root["vectors"] as List<Map<String, Any?>>
    }

    @Suppress("UNCHECKED_CAST")
    private fun problemFrom(v: Map<String, Any?>): Problem {
        val size = (v["size"] as Long).toInt()
        val bonuses = MutableList(size) { MutableList(size) { Bonus.NONE } }
        (v["bonuses"] as? List<Map<String, Any?>>)?.forEach { e ->
            val r = (e["row"] as Long).toInt()
            val c = (e["col"] as Long).toInt()
            bonuses[r][c] = when (e["type"] as String) {
                "DL" -> Bonus.DL
                "TL" -> Bonus.TL
                "DW" -> Bonus.DW
                "TW" -> Bonus.TW
                else -> Bonus.NONE
            }
        }
        val start = v["start"] as List<Any?>
        val letterValues = HashMap<Char, Int>()
        (v["letterValues"] as Map<String, Any?>).forEach { (k, value) ->
            letterValues[if (k.isEmpty()) '?' else k[0]] = (value as Long).toInt()
        }
        return Problem(
            size = size,
            bonuses = bonuses.map { it.toList() },
            startRow = (start[0] as Long).toInt(),
            startCol = (start[1] as Long).toInt(),
            letterValues = letterValues,
            bingoBonus = (v["bingoBonus"] as Long).toInt(),
            bingoTiles = (v["bingoTiles"] as Long).toInt(),
            board = (v["board"] as List<Any?>).map { it as String },
            rack = v["rack"] as String,
            dictionary = (v["dictionary"] as List<Any?>).map { it as String },
        )
    }

    private fun resultLine(id: String, m: Move?): String =
        if (m == null) "$id NULL 0 - -"
        else "$id ${m.word} ${m.score} ${m.direction} ${m.startRow},${m.startCol}"

    @Test
    fun allSharedVectors() {
        val vectors = loadVectors()
        assertEquals("expected 10 shared vectors", 10, vectors.size)
        val lines = ArrayList<String>()
        for (v in vectors) {
            val id = v["id"] as String
            val p = problemFrom(v)
            val got = Solver.findBestMove(p)
            lines.add(resultLine(id, got))
            if (v["assertLegalityAndAgreement"] == true) {
                assertNotNull("$id: expected a legal move for the fixture", got)
                val err = MoveChecker.verify(p, got!!)
                assertNull("$id: independent legality/scoring check: $err", err)
                // Cross-core agreement with the C++ reference result.
                val ref = cppReference[id]
                assertNotNull("$id: missing C++ reference result", ref)
                assertEquals("$id: Kotlin/C++ agreement", "$id $ref", resultLine(id, got))
            } else {
                val exp = v["expected"] as? Map<String, Any?>
                if (!v.containsKey("expected")) fail("$id: no expected field")
                if (exp == null) {
                    assertNull("$id: expected null", got)
                } else {
                    assertNotNull("$id: expected a move, solver returned null", got)
                    val start = exp["start"] as List<Any?>
                    val end = exp["end"] as List<Any?>
                    val want = Move(
                        word = exp["word"] as String,
                        score = (exp["score"] as Long).toInt(),
                        direction = exp["direction"] as String,
                        startRow = (start[0] as Long).toInt(),
                        startCol = (start[1] as Long).toInt(),
                        endRow = (end[0] as Long).toInt(),
                        endCol = (end[1] as Long).toInt(),
                    )
                    assertEquals("$id: exact expected move", want, got)
                    val err = MoveChecker.verify(p, got!!)
                    assertNull("$id: independent checker agrees: $err", err)
                }
            }
        }
        // Diagnostic parity with the C++ runner's vector-results.txt.
        println(lines.joinToString("\n"))
        assertTrue(lines.any { it.startsWith("synthetic-1") && it.contains("CATS 14") })
    }
}
