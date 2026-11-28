package com.makoallc.wordshelper.core

import kotlin.math.max

/**
 * Independent verification of a returned move, written separately from
 * the solver (mirrors windows/tests/checker.cpp): rebuilds the
 * resulting board, re-derives the main word and every cross word from
 * the grid, checks all legality rules from SPEC.md, and recomputes the
 * score from scratch. Returns null when the move is legal and its
 * score agrees; otherwise an error message.
 */
object MoveChecker {

    fun verify(p: Problem, m: Move): String? {
        fun valueOf(ch: Char): Int = p.letterValues[ch] ?: 0
        fun lmult(r: Int, c: Int): Int = when (p.bonuses[r][c]) {
            Bonus.DL -> 2
            Bonus.TL -> 3
            else -> 1
        }
        fun wmult(r: Int, c: Int): Int = when (p.bonuses[r][c]) {
            Bonus.DW -> 2
            Bonus.TW -> 3
            else -> 1
        }
        // Dictionary membership where '?' in the candidate matches any
        // letter (a blank tile already on the board).
        fun inDict(dict: Set<String>, w: String): Boolean {
            if ('?' !in w) return dict.contains(w)
            for (d in dict) {
                if (d.length != w.length) continue
                var ok = true
                for (i in w.indices) {
                    if (w[i] != '?' && w[i] != d[i]) {
                        ok = false
                        break
                    }
                }
                if (ok) return true
            }
            return false
        }

        val n = p.size
        if (m.direction != "across" && m.direction != "down") return "bad direction"
        val across = m.direction == "across"
        val len = m.word.length
        if (len < 2) return "main word shorter than 2"
        val er = m.startRow + if (across) 0 else len - 1
        val ec = m.startCol + if (across) len - 1 else 0
        if (er != m.endRow || ec != m.endCol) return "end does not match word length"
        if (m.startRow < 0 || m.startCol < 0 || er >= n || ec >= n) return "out of bounds"

        val dict = p.dictionary.toSet()
        if (!dict.contains(m.word)) return "main word not in dictionary"

        // Resulting grid + placed cells.
        val grid = p.board.map { it.toCharArray() }
        data class Placed(val r: Int, val c: Int, val letter: Char)
        val placed = ArrayList<Placed>()
        var coversBoard = false
        var coversStart = false
        for (i in 0 until len) {
            val r = m.startRow + if (across) 0 else i
            val c = m.startCol + if (across) i else 0
            val b = p.board[r][c]
            if (b == '.') {
                placed.add(Placed(r, c, m.word[i]))
                grid[r][c] = m.word[i]
            } else {
                coversBoard = true
                if (b != '?' && b != m.word[i]) return "word disagrees with board tile"
                if (b == '?') grid[r][c] = m.word[i]
            }
            if (r == p.startRow && c == p.startCol) coversStart = true
        }
        if (placed.isEmpty()) return "places no tiles"
        if (placed.size > p.rack.length) return "places more tiles than the rack holds"

        // The span must be the full contiguous run in the resulting grid.
        val br = m.startRow - if (across) 0 else 1
        val bc = m.startCol - if (across) 1 else 0
        if (br >= 0 && bc >= 0 && p.board[br][bc] != '.') return "run extends before start"
        val ar = er + if (across) 0 else 1
        val ac = ec + if (across) 1 else 0
        if (ar < n && ac < n && p.board[ar][ac] != '.') return "run extends past end"

        val boardEmpty = p.board.all { row -> row.all { it == '.' } }
        if (boardEmpty) {
            if (!coversStart) return "empty-board move does not cover start"
        } else if (!coversBoard) {
            var adj = false
            val offs = arrayOf(
                intArrayOf(-1, 0), intArrayOf(1, 0),
                intArrayOf(0, -1), intArrayOf(0, 1),
            )
            for (pl in placed) {
                for (o in offs) {
                    val nr = pl.r + o[0]
                    val nc = pl.c + o[1]
                    if (nr in 0 until n && nc in 0 until n && p.board[nr][nc] != '.') adj = true
                }
            }
            if (!adj) return "move does not connect to the board"
        }

        val rackCount = IntArray(256)
        for (ch in p.rack) rackCount[ch.code]++
        val blanksAvail = rackCount['?'.code]
        val k = placed.size

        // Cross words from the resulting grid (membership does not
        // depend on blank assignment).
        data class CrossInfo(val word: String, val placedIdx: Int, val r: Int, val c: Int)
        val crosses = ArrayList<CrossInfo>()
        val dr = if (across) 1 else 0
        val dc = if (across) 0 else 1
        for (i in 0 until k) {
            val r = placed[i].r
            val c = placed[i].c
            var r0 = r
            var c0 = c
            while (r0 - dr >= 0 && c0 - dc >= 0 && grid[r0 - dr][c0 - dc] != '.') {
                r0 -= dr; c0 -= dc
            }
            var r1 = r
            var c1 = c
            while (r1 + dr < n && c1 + dc < n && grid[r1 + dr][c1 + dc] != '.') {
                r1 += dr; c1 += dc
            }
            val runLen = if (dr != 0) r1 - r0 + 1 else c1 - c0 + 1
            if (runLen < 2) continue
            val w = StringBuilder()
            var rr = r0
            var cc = c0
            while (true) {
                // A pre-existing blank tile keeps its unknown letter.
                w.append(
                    if (p.board[rr][cc] == '?' && !(rr == r && cc == c)) '?' else grid[rr][cc],
                )
                if (rr == r1 && cc == c1) break
                rr += dr; cc += dc
            }
            if (!inDict(dict, w.toString())) return "cross word not in dictionary: $w"
            crosses.add(CrossInfo(w.toString(), i, r, c))
        }

        // Rack feasibility + score over every subset of placed tiles
        // treated as blank-played.
        var bestScore = Int.MIN_VALUE
        for (mask in 0 until (1 shl k)) {
            var blanksUsed = 0
            val need = IntArray(256)
            for (i in 0 until k) {
                if (mask and (1 shl i) != 0) blanksUsed++
                else need[placed[i].letter.code]++
            }
            if (blanksUsed > blanksAvail) continue
            var feasible = true
            for (ch in 0 until 256) {
                if (need[ch] > rackCount[ch]) feasible = false
            }
            if (!feasible) continue

            fun isBlankPlayed(idx: Int): Boolean = mask and (1 shl idx) != 0

            // Main word score.
            val placedAt = IntArray(len) { -1 }
            for (i in 0 until k) {
                val idx = if (across) placed[i].c - m.startCol else placed[i].r - m.startRow
                placedAt[idx] = i
            }
            var sum = 0L
            var wm = 1
            for (i in 0 until len) {
                val r = m.startRow + if (across) 0 else i
                val c = m.startCol + if (across) i else 0
                if (placedAt[i] < 0) {
                    sum += if (p.board[r][c] == '?') 0 else valueOf(m.word[i])
                } else {
                    if (!isBlankPlayed(placedAt[i])) {
                        sum += valueOf(m.word[i]).toLong() * lmult(r, c)
                    }
                    wm *= wmult(r, c)
                }
            }
            var total = sum * wm
            // Cross word scores.
            for (ci in crosses) {
                var cs = 0L
                var r0 = ci.r
                var c0 = ci.c
                while (r0 - dr >= 0 && c0 - dc >= 0 && grid[r0 - dr][c0 - dc] != '.') {
                    r0 -= dr; c0 -= dc
                }
                var r1 = ci.r
                var c1 = ci.c
                while (r1 + dr < n && c1 + dc < n && grid[r1 + dr][c1 + dc] != '.') {
                    r1 += dr; c1 += dc
                }
                var rr = r0
                var cc = c0
                while (true) {
                    if (rr == ci.r && cc == ci.c) {
                        if (!isBlankPlayed(ci.placedIdx)) {
                            cs += valueOf(grid[rr][cc]).toLong() * lmult(rr, cc)
                        }
                    } else {
                        cs += if (p.board[rr][cc] == '?') 0 else valueOf(grid[rr][cc])
                    }
                    if (rr == r1 && cc == c1) break
                    rr += dr; cc += dc
                }
                total += cs * wmult(ci.r, ci.c)
            }
            if (k == p.bingoTiles) total += p.bingoBonus
            bestScore = max(bestScore, total.toInt())
        }
        if (bestScore == Int.MIN_VALUE) return "rack cannot supply the placed tiles"
        if (bestScore != m.score) {
            return "score disagreement: move claims ${m.score}, checker recomputes $bestScore"
        }
        return null
    }
}
