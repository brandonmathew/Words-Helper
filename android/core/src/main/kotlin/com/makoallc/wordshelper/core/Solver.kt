package com.makoallc.wordshelper.core

import kotlin.math.max

/**
 * Solver core implementing shared/SPEC.md exactly. Same contract and
 * tie-breaking as the C++ core in windows/: for identical inputs both
 * cores return identical moves.
 *
 * The search follows the spec's candidate set (every dictionary word in
 * every legal placement, with cross-checks on each newly placed tile)
 * and the spec's scoring (letter/word multipliers on newly placed
 * tiles only, cross words, bingo). Internal search order does not
 * affect the result because candidates are compared with the spec's
 * total tie-breaking order.
 *
 * Nothing about board size, bonus layout, start cell, letter values, or
 * bingo is hard-coded; all of it arrives in [Problem].
 */

enum class Bonus { NONE, DL, TL, DW, TW }

data class Problem(
    val size: Int,
    /** bonuses[row][col] */
    val bonuses: List<List<Bonus>>,
    val startRow: Int,
    val startCol: Int,
    /** Letter -> points, including '?' (blank) = 0. */
    val letterValues: Map<Char, Int>,
    val bingoBonus: Int,
    val bingoTiles: Int = 7,
    /** '.' empty, 'A'-'Z' tile, '?' blank tile already on the board. */
    val board: List<String>,
    /** Player's tiles; '?' is a blank wildcard. */
    val rack: String,
    val dictionary: List<String>,
)

data class Move(
    val word: String,
    val score: Int,
    /** "across" or "down" */
    val direction: String,
    val startRow: Int,
    val startCol: Int,
    val endRow: Int,
    val endCol: Int,
)

object Solver {

    /** Spec tie-breaking: true when [a] ranks before [b]. */
    fun ranksBefore(a: Move, b: Move): Boolean {
        if (a.score != b.score) return a.score > b.score
        val da = if (a.direction == "across") 0 else 1
        val db = if (b.direction == "across") 0 else 1
        if (da != db) return da < db
        if (a.word != b.word) return a.word < b.word
        if (a.startRow != b.startRow) return a.startRow < b.startRow
        return a.startCol < b.startCol
    }

    fun findBestMove(p: Problem): Move? {
        val n = p.size
        if (n <= 0 || p.board.size != n) return null

        val dictSet = HashSet<String>()
        val dictWords = ArrayList<String>()
        for (w in p.dictionary) {
            if (w.length >= 2 && dictSet.add(w)) dictWords.add(w)
        }

        val boardEmpty = p.board.all { row -> row.all { it == '.' } }

        var best: Move? = null

        for (dir in 0..1) {
            val dr = if (dir == 1) 1 else 0
            val dc = if (dir == 0) 1 else 0
            val pr = dc // perpendicular unit vector
            val pc = dr
            for (word in dictWords) {
                val len = word.length
                if (len > n) continue
                for (sr in 0 until n) {
                    for (sc in 0 until n) {
                        val er = sr + dr * (len - 1)
                        val ec = sc + dc * (len - 1)
                        if (er >= n || ec >= n) continue
                        // The main word must be the whole contiguous run:
                        // cells just outside the span must be empty/off-board.
                        val br = sr - dr
                        val bc = sc - dc
                        if (br >= 0 && bc >= 0 && occupied(p, br, bc)) continue
                        val ar = er + dr
                        val ac = ec + dc
                        if (ar < n && ac < n && occupied(p, ar, ac)) continue

                        val pl = Placement(p, dictSet, word, dir, sr, sc)
                        var ok = true
                        var coversBoard = false
                        var coversStart = false
                        for (i in 0 until len) {
                            val r = sr + dr * i
                            val c = sc + dc * i
                            val b = p.board[r][c]
                            if (b == '.') {
                                pl.newIdx.add(i)
                            } else {
                                coversBoard = true
                                if (b != '?' && b != word[i]) {
                                    ok = false
                                    break
                                }
                            }
                            if (r == p.startRow && c == p.startCol) coversStart = true
                        }
                        if (!ok) continue
                        if (pl.newIdx.isEmpty()) continue
                        if (pl.newIdx.size > p.rack.length) continue

                        if (boardEmpty) {
                            if (!coversStart) continue
                        } else if (!coversBoard) {
                            // Must place a tile orthogonally adjacent to
                            // a board tile.
                            var adj = false
                            val offs = arrayOf(
                                intArrayOf(-1, 0), intArrayOf(1, 0),
                                intArrayOf(0, -1), intArrayOf(0, 1),
                            )
                            for (idx in pl.newIdx) {
                                val r = sr + dr * idx
                                val c = sc + dc * idx
                                for (o in offs) {
                                    val nr = r + o[0]
                                    val nc = c + o[1]
                                    if (nr in 0 until n && nc in 0 until n &&
                                        occupied(p, nr, nc)
                                    ) adj = true
                                }
                            }
                            if (!adj) continue
                        }

                        // Cross-checks: build each new tile's perpendicular run.
                        for (idx in pl.newIdx) {
                            val r = sr + dr * idx
                            val c = sc + dc * idx
                            var r0 = r
                            var c0 = c
                            while (r0 - pr >= 0 && c0 - pc >= 0 &&
                                occupied(p, r0 - pr, c0 - pc)
                            ) {
                                r0 -= pr; c0 -= pc
                            }
                            var r1 = r
                            var c1 = c
                            while (r1 + pr < n && c1 + pc < n &&
                                occupied(p, r1 + pr, c1 + pc)
                            ) {
                                r1 += pr; c1 += pc
                            }
                            val runLen = if (pr != 0) r1 - r0 + 1 else c1 - c0 + 1
                            val run = CrossRun()
                            if (runLen >= 2) {
                                run.tilePos = if (pr != 0) r - r0 else c - c0
                                var rr = r0
                                var cc = c0
                                while (true) {
                                    if (rr == r && cc == c) {
                                        run.letters += word[idx]
                                    } else {
                                        run.letters += p.board[rr][cc]
                                        if (p.board[rr][cc] == '?') run.hasBoardBlank = true
                                    }
                                    if (rr == r1 && cc == c1) break
                                    rr += pr; cc += pc
                                }
                                if (!pl.crossWordOk(run, word[idx])) {
                                    ok = false
                                    break
                                }
                            }
                            pl.crosses.add(run)
                        }
                        if (!ok) continue

                        val score = pl.bestScore()
                        if (score == Int.MIN_VALUE) continue // rack cannot supply

                        val m = Move(
                            word = word,
                            score = score,
                            direction = if (dir == 0) "across" else "down",
                            startRow = sr, startCol = sc,
                            endRow = er, endCol = ec,
                        )
                        if (best == null || ranksBefore(m, best!!)) best = m
                    }
                }
            }
        }
        return best
    }

    private fun occupied(p: Problem, r: Int, c: Int): Boolean = p.board[r][c] != '.'

    private fun letterValue(p: Problem, ch: Char): Int = p.letterValues[ch] ?: 0

    private fun letterMult(p: Problem, r: Int, c: Int): Int = when (p.bonuses[r][c]) {
        Bonus.DL -> 2
        Bonus.TL -> 3
        else -> 1
    }

    private fun wordMult(p: Problem, r: Int, c: Int): Int = when (p.bonuses[r][c]) {
        Bonus.DW -> 2
        Bonus.TW -> 3
        else -> 1
    }

    /** A perpendicular run through a newly placed tile. */
    private class CrossRun {
        var letters: String = "" // board letters; '?' = blank tile on board
        var tilePos: Int = -1    // position of the new tile within letters
        var hasBoardBlank: Boolean = false
    }

    /** One candidate placement being scored. */
    private class Placement(
        val p: Problem,
        val dict: Set<String>,
        val word: String,
        val dir: Int, // 0 across, 1 down
        val sr: Int,
        val sc: Int,
    ) {
        /** Indices (into word) of newly placed tiles, in order. */
        val newIdx = ArrayList<Int>()

        /** Parallel to newIdx; empty letters when the run has length 1. */
        val crosses = ArrayList<CrossRun>()

        /** Cross word dictionary check that tolerates board blanks ('?'). */
        fun crossWordOk(run: CrossRun, tileLetter: Char): Boolean {
            val w = StringBuilder(run.letters)
            w.setCharAt(run.tilePos, tileLetter)
            if (!run.hasBoardBlank) return dict.contains(w.toString())
            // Pattern match: '?' matches any single letter.
            for (cand in dict) {
                if (cand.length != w.length) continue
                var ok = true
                for (i in w.indices) {
                    if (w[i] != '?' && w[i] != cand[i]) {
                        ok = false
                        break
                    }
                }
                if (ok) return true
            }
            return false
        }

        /**
         * Score one full assignment. blank[k] says newIdx[k] was played
         * from a rack blank.
         */
        fun scoreAssignment(blank: BooleanArray): Int {
            var total = 0
            // Main word.
            run {
                var sum = 0L
                var wm = 1
                val isNew = BooleanArray(word.length)
                for (idx in newIdx) isNew[idx] = true
                for (i in word.indices) {
                    val r = sr + if (dir == 1) i else 0
                    val c = sc + if (dir == 0) i else 0
                    if (!isNew[i]) {
                        val b = p.board[r][c]
                        sum += if (b == '?') 0 else letterValue(p, word[i])
                    }
                }
                for (k in newIdx.indices) {
                    val i = newIdx[k]
                    val r = sr + if (dir == 1) i else 0
                    val c = sc + if (dir == 0) i else 0
                    if (!blank[k]) {
                        sum += letterValue(p, word[i]).toLong() * letterMult(p, r, c)
                    }
                    wm *= wordMult(p, r, c)
                }
                total += (sum * wm).toInt()
            }
            // Cross words.
            for (k in newIdx.indices) {
                val run = crosses[k]
                if (run.letters.isEmpty()) continue
                val i = newIdx[k]
                val r = sr + if (dir == 1) i else 0
                val c = sc + if (dir == 0) i else 0
                var sum = 0L
                for (j in run.letters.indices) {
                    if (j == run.tilePos) {
                        if (!blank[k]) {
                            sum += letterValue(p, word[i]).toLong() * letterMult(p, r, c)
                        }
                    } else {
                        sum += if (run.letters[j] == '?') 0 else letterValue(p, run.letters[j])
                    }
                }
                total += (sum * wordMult(p, r, c)).toInt()
            }
            if (newIdx.size == p.bingoTiles) total += p.bingoBonus
            return total
        }

        /**
         * Best score over all rack assignments, or Int.MIN_VALUE when the
         * rack cannot supply the new tiles.
         */
        fun bestScore(): Int {
            val rackCount = IntArray(256)
            for (ch in p.rack) rackCount[ch.code]++
            val blank = BooleanArray(newIdx.size)
            var best = Int.MIN_VALUE

            fun dfs(k: Int) {
                if (k == newIdx.size) {
                    best = max(best, scoreAssignment(blank))
                    return
                }
                val need = word[newIdx[k]]
                if (rackCount[need.code] > 0) {
                    rackCount[need.code]--; blank[k] = false
                    dfs(k + 1)
                    rackCount[need.code]++
                }
                if (rackCount['?'.code] > 0) {
                    rackCount['?'.code]--; blank[k] = true
                    dfs(k + 1)
                    rackCount['?'.code]++
                }
            }
            dfs(0)
            return best
        }
    }
}
