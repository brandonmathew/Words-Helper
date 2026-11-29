package com.makoallc.wordshelper.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Offline board detection (Stage 2), a line-for-line Kotlin port of the
 * Windows detector in windows/src/detect.cpp — same pipeline, same
 * constants, same decisions, so both platforms read a screenshot the
 * same way:
 *   1. Locate the board: capped gradient profiles -> candidate grid
 *      lattices per axis -> joint row/column lattice verification ->
 *      per-line snapping to gradient peaks.
 *   2. Classify each cell from its interior: start marker (purple '+'),
 *      tile (one dominant glyph) vs bonus cell (colour family + the
 *      printed DL/TL/DW/TW label's first letter) vs plain empty.
 *   3. Read tile letters with a trained classifier (GlyphModel) over
 *      the normalised 48x48 glyph mask.
 *   4. Complete cells the image cannot show (tiles cover their bonus)
 *      from a known-layout fingerprint when no visible bonus contradicts
 *      it and agreement is overwhelming; otherwise leave them unknown.
 *   5. Find the rack as a row of tile-coloured squares below the board
 *      and read its letters the same way.
 *
 * Manual framing (issue #50): the shipped app no longer runs the
 * board-finding stages above. [detectFramed] takes the board
 * rectangle and size the user framed by hand, divides the rectangle
 * into an even grid, and runs stages 2-3 on it; the rack is read from
 * a second user-framed rectangle as exactly seven slots (or not read
 * at all when the user says there is no rack). In the framed path a
 * known-layout fingerprint is only a cross-check: it can report a
 * matched layout name but never fills or overrides any cell, so every
 * bonus the solver sees was read from the image itself. [detectBoard]
 * (the automatic pipeline) remains for tests and comparison.
 *
 * Pure image processing on a [RasterImage]; no Android or file access,
 * so the whole pipeline is unit-testable on the JVM.
 */

/** An axis-aligned rectangle in image pixels (right/bottom exclusive-ish edges). */
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

enum class BonusSource { NONE, DETECTED, FINGERPRINT }

data class KnownLayout(
    val name: String,
    val size: Int,
    val startRow: Int,
    val startCol: Int,
    /** bonuses[row][col], Bonus.NONE where the layout has no premium. */
    val bonuses: List<List<Bonus>>,
)

data class Detection(
    val ok: Boolean = false,
    /** Board rectangle in image pixels (outer edges of the outer cells). */
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val pitchX: Double = 0.0,
    val pitchY: Double = 0.0,
    /** Lattice verification score (higher = stronger grid fit). */
    val boardScore: Double = 0.0,
    val size: Int = 0,
    /** '.' empty, 'A'-'Z' tile. */
    val board: List<String> = emptyList(),
    val bonuses: List<List<Bonus>> = emptyList(),
    val bonusSource: List<List<BonusSource>> = emptyList(),
    /** 0 when no bonus. */
    val bonusConfidence: List<List<Float>> = emptyList(),
    /** 0 when no tile. */
    val tileConfidence: List<List<Float>> = emptyList(),
    val startRow: Int = -1,
    val startCol: Int = -1,
    val startConfidence: Float = 0f,
    /**
     * Best known-layout agreement over the DETECTED bonus cells
     * (issue #54): how many detected bonuses match the closest known
     * layout, and how many contradict it. The adoption rule for
     * [fingerprintUsed] is strict (a single contradiction blocks
     * it); these raw counts let callers judge "does this region read
     * as a known board" with a tolerant threshold.
     */
    val fingerprintAgree: Int = 0,
    val fingerprintDisagree: Int = 0,
    /** Rack letters only, ready for the solver. */
    val rack: String = "",
    /** Rack slots left to right; '?' marks a slot with no readable letter. */
    val rackDisplay: String = "",
    val rackConfidence: List<Float> = emptyList(),
    val fingerprintUsed: Boolean = false,
    val fingerprintName: String = "",
)

// ---------------- basic image helpers ----------------

/** Float RGB image, same layout as the C++ FImage. */
private class FImage(val w: Int, val h: Int, val px: FloatArray) {
    fun r(x: Int, y: Int): Float = px[(y * w + x) * 3]
    fun g(x: Int, y: Int): Float = px[(y * w + x) * 3 + 1]
    fun b(x: Int, y: Int): Float = px[(y * w + x) * 3 + 2]
}

private fun toFloat(img: RasterImage): FImage {
    val px = FloatArray(img.pixels.size * 3)
    for (i in img.pixels.indices) {
        val v = img.pixels[i]
        px[i * 3] = ((v shr 16) and 0xFF).toFloat()
        px[i * 3 + 1] = ((v shr 8) and 0xFF).toFloat()
        px[i * 3 + 2] = (v and 0xFF).toFloat()
    }
    return FImage(img.width, img.height, px)
}

/** HSV with h in degrees [0,360), s and v in [0,1]. Matches Python colorsys. */
private fun rgbToHsv(rIn: Float, gIn: Float, bIn: Float, out: FloatArray) {
    val r = rIn / 255f
    val g = gIn / 255f
    val b = bIn / 255f
    val mx = max(r, max(g, b))
    val mn = min(r, min(g, b))
    out[2] = mx
    val d = mx - mn
    out[1] = if (mx == 0f) 0f else d / mx
    if (d == 0f) {
        out[0] = 0f
        return
    }
    var h = when (mx) {
        r -> 60f * ((g - b) / d % 6f)
        g -> 60f * ((b - r) / d + 2f)
        else -> 60f * ((r - g) / d + 4f)
    }
    if (h < 0f) h += 360f
    out[0] = h
}

/** C++ std::lround (half away from zero) for the values used here. */
private fun lround(x: Double): Int = Math.round(x).toInt()

// ---------------- board location ----------------

private class Gradients(
    val w: Int,
    val h: Int,
    val gx: IntArray,
    val gy: IntArray,
    val colPS: LongArray, // (h+1)*w
    val rowPS: LongArray, // h*(w+1)
)

private fun computeGradients(img: FImage): Gradients {
    val w = img.w
    val h = img.h
    val gray = FloatArray(w * h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            gray[y * w + x] = (img.r(x, y) + img.g(x, y) + img.b(x, y)) / 3f
        }
    }
    val gx = IntArray(w * h)
    val gy = IntArray(w * h)
    val cap = 40f
    for (y in 0 until h) {
        for (x in 0 until w) {
            if (x > 0) {
                val d = abs(gray[y * w + x] - gray[y * w + x - 1])
                gx[y * w + x] = min(d, cap).toInt()
            }
            if (y > 0) {
                val d = abs(gray[y * w + x] - gray[(y - 1) * w + x])
                gy[y * w + x] = min(d, cap).toInt()
            }
        }
    }
    val colPS = LongArray((h + 1) * w)
    for (y in 0 until h) {
        for (x in 0 until w) {
            colPS[(y + 1) * w + x] = colPS[y * w + x] + gx[y * w + x]
        }
    }
    val rowPS = LongArray(h * (w + 1))
    for (y in 0 until h) {
        for (x in 0 until w) {
            rowPS[y * (w + 1) + x + 1] = rowPS[y * (w + 1) + x] + gy[y * w + x]
        }
    }
    return Gradients(w, h, gx, gy, colPS, rowPS)
}

/** Vertical-edge profile summed over rows [y0,y1). */
private fun profileX(gr: Gradients, y0In: Int, y1In: Int): DoubleArray {
    val p = DoubleArray(gr.w)
    val y0 = max(0, y0In)
    val y1 = min(gr.h, y1In)
    if (y1 <= y0) return p
    for (x in 0 until gr.w) {
        p[x] = (gr.colPS[y1 * gr.w + x] - gr.colPS[y0 * gr.w + x]).toDouble()
    }
    return p
}

/** Horizontal-edge profile summed over cols [x0,x1). */
private fun profileY(gr: Gradients, x0In: Int, x1In: Int): DoubleArray {
    val p = DoubleArray(gr.h)
    val x0 = max(0, x0In)
    val x1 = min(gr.w, x1In)
    if (x1 <= x0) return p
    for (y in 0 until gr.h) {
        p[y] = (gr.rowPS[y * (gr.w + 1) + x1] - gr.rowPS[y * (gr.w + 1) + x0]).toDouble()
    }
    return p
}

private fun percentile(vIn: List<Double>, pct: Double): Double {
    if (vIn.isEmpty()) return 0.0
    val v = vIn.sorted()
    val rank = pct / 100.0 * (v.size - 1)
    val lo = floor(rank).toInt()
    val hi = kotlin.math.ceil(rank).toInt()
    if (lo == hi) return v[lo]
    return v[lo] + (v[hi] - v[lo]) * (rank - lo)
}

// Lattice line-quality statistic: the mean of the three weakest line
// values. A plain low percentile silently discards the weakest ~15% of
// a lattice's lines, which let a lattice extend past the board over
// unsupported lines and still score like the true board (issue #33).
// Averaging the three weakest values keeps tolerance for one genuinely
// weak line, while two unsupported lines collapse the score.
private fun weakLineScore(vals: List<Double>): Double {
    if (vals.isEmpty()) return 0.0
    val v = vals.sorted()
    val k = min(3, v.size)
    var sum = 0.0
    for (i in 0 until k) sum += v[i]
    return sum / k
}

private fun lineVal(p: DoubleArray, x: Double): Double {
    val lo = max(0, Math.round(x).toInt() - 3)
    val hi = min(p.size, Math.round(x).toInt() + 4)
    var best = 0.0
    for (i in lo until hi) best = max(best, p[i])
    return best
}

private data class Lattice(val score: Double, val first: Double, val pitch: Double, val n: Int)

private fun findLattices(
    p: DoubleArray,
    pmin: Double = 22.0,
    pmax: Double = 115.0,
    topk: Int = 25,
): List<Lattice> {
    val thr = 0.15 * percentile(p.toList(), 99.5)
    val cand = ArrayList<Int>()
    for (i in 2 until p.size - 2) {
        if (p[i] >= thr && p[i] >= p[i - 1] && p[i] >= p[i + 1] &&
            p[i] >= p[i - 2] && p[i] >= p[i + 2]
        ) {
            cand.add(i)
        }
    }
    val res = ArrayList<Lattice>()
    for (a in cand) {
        for (b in cand) {
            val d = (b - a).toDouble()
            if (d < 180) continue
            for (n in 5..25) {
                val pitch = d / n
                if (pitch < pmin || pitch > pmax) continue
                val vals = ArrayList<Double>(n + 1)
                for (k in 0..n) vals.add(lineVal(p, a + pitch * k))
                res.add(Lattice(weakLineScore(vals) * (n + 1), a.toDouble(), pitch, n))
            }
        }
    }
    res.sortByDescending { it.score }
    val out = ArrayList<Lattice>()
    for (l in res) {
        var dup = false
        for (o in out) {
            if (abs(l.first - o.first) <= 5 && abs(l.pitch - o.pitch) <= 1.5 && l.n == o.n) {
                dup = true
                break
            }
        }
        if (!dup) out.add(l)
        if (out.size >= topk) break
    }
    return out
}

private class BoardFit {
    var ok = false
    var score = 0.0
    var cols = Lattice(0.0, 0.0, 0.0, 0)
    var rows = Lattice(0.0, 0.0, 0.0, 0)
}

private fun findBoard(gr: Gradients): BoardFit {
    val pv = profileX(gr, 0, gr.h)
    val ph = profileY(gr, 0, gr.w)
    val cols = findLattices(pv)
    val rows = findLattices(ph)
    val best = BoardFit()
    for (c in cols) {
        for (r in rows) {
            if (c.n != r.n) continue
            val mp = (c.pitch + r.pitch) / 2
            if (abs(c.pitch - r.pitch) > 0.08 * mp) continue
            val cs = c.pitch * c.n
            val rs = r.pitch * r.n
            if (abs(cs - rs) > 0.08 * (cs + rs) / 2) continue
            val pv2 = profileX(gr, r.first.toInt(), (r.first + rs).toInt())
            val ph2 = profileY(gr, c.first.toInt(), (c.first + cs).toInt())
            val cv = ArrayList<Double>(c.n + 1)
            val rv = ArrayList<Double>(r.n + 1)
            for (k in 0..c.n) cv.add(lineVal(pv2, c.first + c.pitch * k))
            for (k in 0..r.n) rv.add(lineVal(ph2, r.first + r.pitch * k))
            val vscore = weakLineScore(cv) + weakLineScore(rv)
            if (!best.ok || vscore > best.score) {
                best.ok = true
                best.score = vscore
                best.cols = c
                best.rows = r
            }
        }
    }
    return best
}

/** Snap each lattice line to the strongest profile value within +-0.3 pitch. */
private fun refineLines(p: DoubleArray, l: Lattice): DoubleArray {
    val pos = DoubleArray(l.n + 1)
    for (k in 0..l.n) {
        val x = l.first + l.pitch * k
        val lo = max(0, (x - l.pitch * 0.3).toInt())
        val hi = min(p.size, (x + l.pitch * 0.3).toInt() + 1)
        var best = lo
        for (i in lo until hi) {
            if (p[i] > p[best]) best = i
        }
        pos[k] = best.toDouble()
    }
    return pos
}

// ---------------- masks and components ----------------

private class Mask(val w: Int, val h: Int, val a: BooleanArray = BooleanArray(w * h)) {
    fun at(x: Int, y: Int): Boolean = a[y * w + x]
    fun count(): Int {
        var s = 0
        for (c in a) if (c) s++
        return s
    }
}

private class Component {
    var mask = Mask(0, 0)
    var area = 0
    var x0 = 0
    var y0 = 0
    var x1 = -1
    var y1 = -1
    fun width(): Int = x1 - x0 + 1
    fun height(): Int = y1 - y0 + 1
    fun fill(): Double =
        if (height() != 0 && width() != 0) area.toDouble() / (width() * height()) else 0.0
    fun cx(): Double = (x0 + x1) / 2.0
    fun cy(): Double = (y0 + y1) / 2.0
}

private fun components(m: Mask): List<Component> {
    val out = ArrayList<Component>()
    val w = m.w
    val h = m.h
    val seen = BooleanArray(m.a.size)
    val stack = IntArray(m.a.size)
    for (sy in 0 until h) {
        for (sx in 0 until w) {
            val s0 = sy * w + sx
            if (!m.a[s0] || seen[s0]) continue
            val c = Component()
            c.mask = Mask(w, h)
            c.x0 = sx
            c.x1 = sx
            c.y0 = sy
            c.y1 = sy
            var top = 0
            stack[top++] = s0
            seen[s0] = true
            while (top > 0) {
                val cur = stack[--top]
                val x = cur % w
                val y = cur / w
                c.mask.a[cur] = true
                c.area++
                if (x < c.x0) c.x0 = x
                if (x > c.x1) c.x1 = x
                if (y < c.y0) c.y0 = y
                if (y > c.y1) c.y1 = y
                // 4-neighbours
                if (x + 1 < w) {
                    val ni = cur + 1
                    if (m.a[ni] && !seen[ni]) {
                        seen[ni] = true
                        stack[top++] = ni
                    }
                }
                if (x - 1 >= 0) {
                    val ni = cur - 1
                    if (m.a[ni] && !seen[ni]) {
                        seen[ni] = true
                        stack[top++] = ni
                    }
                }
                if (y + 1 < h) {
                    val ni = cur + w
                    if (m.a[ni] && !seen[ni]) {
                        seen[ni] = true
                        stack[top++] = ni
                    }
                }
                if (y - 1 >= 0) {
                    val ni = cur - w
                    if (m.a[ni] && !seen[ni]) {
                        seen[ni] = true
                        stack[top++] = ni
                    }
                }
            }
            out.add(c)
        }
    }
    return out
}

private fun zeroFrame(m: Mask, f: Int) {
    for (y in 0 until m.h) {
        for (x in 0 until m.w) {
            if (x < f || y < f || x >= m.w - f || y >= m.h - f) m.a[y * m.w + x] = false
        }
    }
}

private fun dilate(m: Mask): Mask {
    val out = Mask(m.w, m.h, m.a.copyOf())
    for (y in 0 until m.h) {
        for (x in 0 until m.w) {
            if (m.at(x, y)) continue
            var near = false
            var dy = -1
            while (dy <= 1 && !near) {
                var dx = -1
                while (dx <= 1 && !near) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx >= 0 && ny >= 0 && nx < m.w && ny < m.h && m.at(nx, ny)) near = true
                    dx++
                }
                dy++
            }
            if (near) out.a[y * m.w + x] = true
        }
    }
    return out
}

/** A rectangular crop of the float image. */
private class Crop(val w: Int, val h: Int, val px: FloatArray) {
    fun r(x: Int, y: Int): Float = px[(y * w + x) * 3]
    fun g(x: Int, y: Int): Float = px[(y * w + x) * 3 + 1]
    fun b(x: Int, y: Int): Float = px[(y * w + x) * 3 + 2]
}

private fun cropRect(img: FImage, x0In: Int, y0In: Int, x1In: Int, y1In: Int): Crop {
    val x0 = max(0, x0In)
    val y0 = max(0, y0In)
    val x1 = min(img.w, x1In)
    val y1 = min(img.h, y1In)
    val w = max(0, x1 - x0)
    val h = max(0, y1 - y0)
    val px = FloatArray(w * h * 3)
    for (y in 0 until h) {
        for (x in 0 until w) {
            px[(y * w + x) * 3] = img.r(x0 + x, y0 + y)
            px[(y * w + x) * 3 + 1] = img.g(x0 + x, y0 + y)
            px[(y * w + x) * 3 + 2] = img.b(x0 + x, y0 + y)
        }
    }
    return Crop(w, h, px)
}

// Contrast ink: pixels far in RGB from the crop's median colour. Catches
// dark letters on bright tiles, white letters on highlighted tiles, and
// white labels on coloured cells alike.
private fun contrastInk(c: Crop, thr: Double = 75.0): Mask {
    val m = Mask(c.w, c.h)
    if (c.w == 0 || c.h == 0) return m
    val rs = FloatArray(c.w * c.h)
    val gs = FloatArray(c.w * c.h)
    val bs = FloatArray(c.w * c.h)
    var i = 0
    for (y in 0 until c.h) {
        for (x in 0 until c.w) {
            rs[i] = c.r(x, y)
            gs[i] = c.g(x, y)
            bs[i] = c.b(x, y)
            i++
        }
    }
    fun med(v: FloatArray): Double {
        val s = v.copyOf()
        s.sort()
        return s[s.size / 2].toDouble()
    }
    val mr = med(rs)
    val mg = med(gs)
    val mb = med(bs)
    for (y in 0 until c.h) {
        for (x in 0 until c.w) {
            val dr = c.r(x, y) - mr
            val dg = c.g(x, y) - mg
            val db = c.b(x, y) - mb
            if (sqrt(dr * dr + dg * dg + db * db) > thr) m.a[y * c.w + x] = true
        }
    }
    zeroFrame(m, 1)
    return m
}

// ---------------- glyph normalisation + OCR ----------------

// Fit the mask's ink bbox into a 48x48 canvas preserving aspect (bilinear
// resample, ink threshold at 100/255) - the same normalisation the
// classifier's training glyphs were generated with.
private fun normalizeGlyph(m: Mask): Mask {
    val out = Mask(48, 48)
    var x0 = m.w
    var y0 = m.h
    var x1 = -1
    var y1 = -1
    for (y in 0 until m.h) {
        for (x in 0 until m.w) {
            if (m.at(x, y)) {
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
            }
        }
    }
    if (x1 < 0) return out
    val bw = x1 - x0 + 1
    val bh = y1 - y0 + 1
    val scale = min(48.0 / bh, 48.0 / bw)
    val nh = max(1, lround(bh * scale))
    val nw = max(1, lround(bw * scale))
    val oy = (48 - nh) / 2
    val ox = (48 - nw) / 2
    for (j in 0 until nh) {
        for (i in 0 until nw) {
            // bilinear sample of the source bbox
            val sx = (i + 0.5) * bw / nw - 0.5
            val sy = (j + 0.5) * bh / nh - 0.5
            val ix = floor(sx).toInt()
            val iy = floor(sy).toInt()
            val fx = sx - ix
            val fy = sy - iy
            var value = 0.0
            for (dy in 0..1) {
                for (dx in 0..1) {
                    val cx = min(bw - 1, max(0, ix + dx))
                    val cy = min(bh - 1, max(0, iy + dy))
                    val wgt = (if (dx != 0) fx else 1 - fx) * (if (dy != 0) fy else 1 - fy)
                    value += wgt * (if (m.at(x0 + cx, y0 + cy)) 255.0 else 0.0)
                }
            }
            if (value > 100.0) out.a[(oy + j) * 48 + (ox + i)] = true
        }
    }
    return out
}

private class LetterRead {
    var ok = false
    var letter: Char = ' '
    var score = 0f // classifier probability of the winning letter
}

// ---------------- letter classifier ----------------

// Trained MLP over the normalised 48x48 glyph mask (see
// windows/docs/letter-classifier.md and windows/tools/
// train_classifier.py). Weights live in GlyphModel (generated from
// windows/include/glyph_model.h); inference is a sparse first layer
// (only ink pixels contribute), a ReLU hidden layer, and a softmax.
// This replaces the old template matching plus per-pair structural
// arbitration wholesale: there is no second decision stage that could
// override the classifier.
private fun classifyGlyph(nm: Mask): Pair<Char, Float> {
    val w1 = GlyphModel.W1
    val w2 = GlyphModel.W2
    val h = GlyphModel.B1.copyOf()
    for (y in 0 until 48) {
        for (x in 0 until 48) {
            if (nm.at(x, y)) {
                val base = (y * 48 + x) * GlyphModel.HIDDEN
                for (j in 0 until GlyphModel.HIDDEN) h[j] += w1[base + j]
            }
        }
    }
    for (j in h.indices) if (h[j] < 0f) h[j] = 0f
    val logits = FloatArray(GlyphModel.CLASSES)
    var mx = -1e30f
    for (c in 0 until GlyphModel.CLASSES) {
        var acc = GlyphModel.B2[c]
        for (j in 0 until GlyphModel.HIDDEN) {
            acc += h[j] * w2[j * GlyphModel.CLASSES + c]
        }
        logits[c] = acc
        if (acc > mx) mx = acc
    }
    var best = 0
    var sum = 0.0
    for (c in 0 until GlyphModel.CLASSES) {
        if (logits[c] > logits[best]) best = c
        sum += exp((logits[c] - mx).toDouble())
    }
    val prob = (exp((logits[best] - mx).toDouble()) / sum).toFloat()
    return ('A' + best) to prob
}

/** Reads one tile glyph: the largest contrast-ink component of the crop. */
private fun readLetter(crop: Crop): LetterRead {
    val out = LetterRead()
    val ink = contrastInk(crop)
    val comps = components(ink)
    if (comps.isEmpty()) return out
    var best = comps[0]
    for (c in comps) if (c.area > best.area) best = c
    // A component spanning (nearly) the whole crop width is not a
    // glyph: it is the tile's base/shadow band under the letter,
    // which on the big WWF tiles rivals the letter's own ink area
    // and otherwise wins the largest-component pick (issue #59:
    // a full rack read as S S K M Q U E at ~0.07 confidence).
    // Prefer the largest component that leaves side margins;
    // fall back to the largest overall when every component
    // spans the crop.
    val bandFree = comps.filter { it.width() < 0.92 * crop.w }
    if (bandFree.isNotEmpty()) {
        best = bandFree[0]
        for (c in bandFree) if (c.area > best.area) best = c
    }
    if (best.area < 0.02 * crop.w * crop.h) return out
    val nm = normalizeGlyph(best.mask)
    val (letter, prob) = classifyGlyph(nm)
    out.ok = true
    out.letter = letter
    out.score = prob
    return out
}

// ---------------- bonus label reading ----------------

// Whiteness mask: bonus labels are near-white text on a coloured cell.
private fun whitenessInk(c: Crop): Mask {
    val m = Mask(c.w, c.h)
    if (c.w == 0 || c.h == 0) return m
    val vals = ArrayList<Double>(c.w * c.h)
    val wmin = FloatArray(c.w * c.h)
    var sum = 0.0
    for (y in 0 until c.h) {
        for (x in 0 until c.w) {
            val w = min(c.r(x, y), min(c.g(x, y), c.b(x, y)))
            wmin[y * c.w + x] = w
            vals.add(w.toDouble())
            sum += w
        }
    }
    val mean = sum / vals.size
    val thr = mean + 0.5 * (percentile(vals, 99.0) - mean)
    for (i in wmin.indices) if (wmin[i].toDouble() > thr) m.a[i] = true
    return m
}

// Label glyphs: components that look like printed letters (tall, solid),
// largest first by area, returned left to right. Border-gloss artefacts
// are thin or hollow and fail the height/fill filters.
private fun labelGlyphs(cell: Crop, dilateFirst: Boolean): List<Component> {
    var m = whitenessInk(cell)
    if (dilateFirst) m = dilate(m)
    zeroFrame(m, 2)
    val comps = components(m)
    val keep = ArrayList<Component>()
    for (c in comps) {
        if (c.area < 8) continue
        if (c.height() < 0.25 * cell.h) continue
        if (c.fill() < 0.18) continue
        keep.add(c)
    }
    if (keep.isEmpty()) return keep
    var maxa = 0
    for (c in keep) maxa = max(maxa, c.area)
    val big = keep.filter { it.area >= 0.3 * maxa }.sortedBy { it.x0 }
    // A component much wider than tall is two glyphs merged: split at the
    // column-projection valley in its middle half.
    val out = ArrayList<Component>()
    for (c in big) {
        if (c.width() > 1.25 * c.height()) {
            val colsum = IntArray(c.width())
            for (y in c.y0..c.y1) {
                for (x in c.x0..c.x1) {
                    if (c.mask.at(x, y)) colsum[x - c.x0]++
                }
            }
            val lo = c.width() / 4
            val hi = 3 * c.width() / 4
            var valley = lo
            for (i in lo until hi) if (colsum[i] < colsum[valley]) valley = i
            val vx = c.x0 + valley
            val left = Component()
            val right = Component()
            for (part in listOf(left, right)) {
                part.mask = Mask(c.mask.w, c.mask.h)
                part.x0 = c.mask.w
                part.y0 = c.mask.h
                part.x1 = -1
                part.y1 = -1
            }
            for (y in c.y0..c.y1) {
                for (x in c.x0..c.x1) {
                    if (!c.mask.at(x, y)) continue
                    val part = if (x < vx) left else right
                    part.mask.a[y * part.mask.w + x] = true
                    part.area++
                    part.x0 = min(part.x0, x)
                    part.x1 = max(part.x1, x)
                    part.y0 = min(part.y0, y)
                    part.y1 = max(part.y1, y)
                }
            }
            if (left.area > 8 && right.area > 8) {
                out.add(left)
                out.add(right)
                continue
            }
        }
        out.add(c)
    }
    return out
}

// Horizontal ink span across the glyph's middle band, as a fraction of
// its width. D's bowl spans wide (~1.0); T's stem is narrow (~0.35).
private fun midspan(g: Component): Double {
    val h = g.height()
    val w = g.width()
    val r0 = g.y0 + (h * 0.35).toInt()
    val r1 = g.y0 + (h * 0.65).toInt()
    var lo = w
    var hi = -1
    for (y in r0..r1) {
        for (x in g.x0..g.x1) {
            if (g.mask.at(x, y)) {
                lo = min(lo, x - g.x0)
                hi = max(hi, x - g.x0)
            }
        }
    }
    if (hi < 0) return 0.0
    return (hi - lo + 1).toDouble() / w
}

/** First letter of the printed bonus label: 'D' or 'T', or 0 if unreadable. */
private fun labelFirstLetter(cell: Crop): Char {
    for (dil in listOf(false, true)) {
        val gs = labelGlyphs(cell, dil)
        if (gs.isNotEmpty()) return if (midspan(gs[0]) > 0.58) 'D' else 'T'
    }
    return ' '
}

// Bonus colour family: letter multipliers (DL/TL) vs word multipliers
// (DW/TW), from hue alone; the label then decides D vs T inside it.
private fun bonusFamily(h: Float, s: Float): Char {
    if (h >= 55f && h <= 165f) return 'L' // green
    if (h >= 175f && h <= 245f) return 'L' // blue
    if (h >= 12f && h <= 50f && s > 0.4f) return 'W' // orange
    if (h >= 325f || h <= 14f) return 'W' // red / pink
    return ' '
}

// ---------------- structural tile test ----------------

// A cell holds a tile when its contrast ink is one dominant, centred
// glyph. Bonus labels instead form a pair of similar glyphs (or one wide
// merged pair); neighbour-tile spill sits at the crop edge and fails the
// centring test.
private fun looksLikeTile(cell: Crop, comps: List<Component>): Boolean {
    val sig = ArrayList<Component>()
    for (c in comps) {
        if (c.area < 8) continue
        if (c.height() < 0.25 * cell.h) continue
        if (c.fill() < 0.18) continue
        sig.add(c)
    }
    if (sig.isEmpty()) return false
    var big = sig[0]
    for (c in sig) if (c.area > big.area) big = c
    if (big.height() < 0.38 * cell.h) return false
    // Wide glyphs: a tile W is genuinely wider than tall (aspect ~1.4)
    // but stands at full tile-letter height; a merged bonus-label pair
    // is wider still and only label height.
    val aspect = big.width().toDouble() / big.height()
    if (aspect > 1.7) return false
    if (aspect > 1.3 && big.height() < 0.48 * cell.h) return false
    val cx = big.cx() / cell.w
    val cy = big.cy() / cell.h
    if (cx < 0.25 || cx > 0.75 || cy < 0.25 || cy > 0.75) return false
    for (c in sig) {
        if (c === big) continue
        // Label pair: the two printed glyphs share a font, so the
        // second glyph is nearly as TALL as the biggest (measured
        // height ratios 0.96-1.00, area ratios 0.44-0.92 across the
        // real frames) — while a tile's companion ink (its value
        // digit, a split glyph part, neighbour spill) is much
        // shorter (<= 0.79) even when its area is comparable.
        if (c.area >= 0.35 * big.area && c.height() >= 0.85 * big.height()) return false
    }
    return true
}

// ---------------- rack ----------------

private fun rackTiles(img: FImage, px: DoubleArray, py: DoubleArray, n: Int): List<Crop> {
    val out = ArrayList<Crop>()
    val pitchX = (px[n] - px[0]) / n
    val pitchY = (py[n] - py[0]) / n
    val pitch = (pitchX + pitchY) / 2
    val boardW = px[n] - px[0]
    val x0 = max(0, (px[0] - 0.15 * boardW).toInt())
    val x1 = min(img.w, (px[n] + 0.15 * boardW).toInt())
    val y0 = (py[n] + 0.1 * pitch).toInt()
    val y1 = min(img.h, (py[n] + 4.2 * pitch).toInt())
    if (y1 <= y0 || x1 <= x0) return out
    // Warm tile colours: red channel clearly above blue.
    val warm = Mask(x1 - x0, y1 - y0)
    for (y in 0 until warm.h) {
        for (x in 0 until warm.w) {
            val r = img.r(x0 + x, y0 + y)
            val b = img.b(x0 + x, y0 + y)
            if (r - b > 30 && r > 120) warm.a[y * warm.w + x] = true
        }
    }
    class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val yc: Double)
    val boxes = ArrayList<Box>()
    for (c in components(warm)) {
        val w = c.width()
        val h = c.height()
        if (w < 0.55 * pitch || w > 2.3 * pitch || h < 0.55 * pitch || h > 2.3 * pitch) continue
        val ar = w.toDouble() / h
        if (ar < 0.65 || ar > 1.5) continue
        if (c.fill() < 0.7) continue
        boxes.add(Box(c.x0 + x0, c.y0 + y0, c.x1 + x0, c.y1 + y0, (c.y0 + c.y1) / 2.0 + y0))
    }
    boxes.sortBy { it.yc }
    val clusters = ArrayList<ArrayList<Box>>()
    for (b in boxes) {
        if (clusters.isNotEmpty()) {
            var mean = 0.0
            for (u in clusters.last()) mean += u.yc
            mean /= clusters.last().size
            if (abs(b.yc - mean) < 0.5 * pitch) {
                clusters.last().add(b)
                continue
            }
        }
        clusters.add(arrayListOf(b))
    }
    if (clusters.isEmpty()) return out
    fun key(v: List<Box>): Pair<Int, Double> {
        var area = 0.0
        for (b in v) area += (b.x1 - b.x0).toDouble() * (b.y1 - b.y0)
        return Pair(v.size, area)
    }
    var best = clusters[0]
    for (cl in clusters) {
        val k = key(cl)
        val kb = key(best)
        if (k.first > kb.first || (k.first == kb.first && k.second > kb.second)) best = cl
    }
    val row = best.sortedBy { it.x0 }
    for (b in row) {
        val w = b.x1 - b.x0
        val h = b.y1 - b.y0
        out.add(
            cropRect(
                img,
                (b.x0 + 0.10 * w).toInt(), (b.y0 + 0.10 * h).toInt(),
                (b.x1 - 0.10 * w).toInt(), (b.y1 - 0.10 * h).toInt(),
            )
        )
    }
    return out
}

// ---------------- main entry ----------------

/** Everything the per-cell classification stage produces. */
private class CellRead(
    val board: List<String>,
    val bonuses: List<List<Bonus>>,
    val bonusSource: List<List<BonusSource>>,
    val bonusConfidence: List<List<Float>>,
    val tileConfidence: List<List<Float>>,
    val startRow: Int,
    val startCol: Int,
    val startConfidence: Float,
    val fingerprintUsed: Boolean,
    val fingerprintName: String,
    val fingerprintAgree: Int,
    val fingerprintDisagree: Int,
)

/**
 * Classifies every cell of the grid [px]/[py] (n+1 line positions per
 * axis): start marker, tile letters, per-cell bonuses. When
 * [fillFromFingerprint] is true (the automatic pipeline), a matched
 * known layout also fills the bonuses of tile-covered cells — the
 * only cells whose bonus the image cannot show. When false (manual
 * framing, issue #50), the fingerprint is a cross-check only: it can
 * report a matched layout name but fills and overrides nothing, so
 * every bonus the solver sees was read from the image itself.
 */
private fun classifyCells(
    f: FImage,
    px: DoubleArray,
    py: DoubleArray,
    n: Int,
    fillFromFingerprint: Boolean,
): CellRead {
    val pitchX = (px[n] - px[0]) / n
    val pitchY = (py[n] - py[0]) / n

    val boardArr = Array(n) { CharArray(n) { '.' } }
    val bonusesArr = Array(n) { Array(n) { Bonus.NONE } }
    val sourceArr = Array(n) { Array(n) { BonusSource.NONE } }
    val bonusConfArr = Array(n) { FloatArray(n) }
    val tileConfArr = Array(n) { FloatArray(n) }
    // Cells covered by a tile: the only cells whose bonus the image
    // cannot show, and therefore the only cells a fingerprint may fill.
    val tile = Array(n) { BooleanArray(n) }
    var startRow = -1
    var startCol = -1
    var startConfidence = 0f

    val hsv = FloatArray(3)
    for (r in 0 until n) {
        for (c in 0 until n) {
            val cell = cropRect(
                f,
                (px[c] + pitchX * 0.13).toInt(), (py[r] + pitchY * 0.13).toInt(),
                (px[c + 1] - pitchX * 0.13).toInt(), (py[r + 1] - pitchY * 0.13).toInt(),
            )
            if (cell.w <= 0 || cell.h <= 0) continue
            var mr = 0.0
            var mg = 0.0
            var mb = 0.0
            for (y in 0 until cell.h) {
                for (x in 0 until cell.w) {
                    mr += cell.r(x, y)
                    mg += cell.g(x, y)
                    mb += cell.b(x, y)
                }
            }
            val cnt = (cell.w * cell.h).toDouble()
            rgbToHsv((mr / cnt).toFloat(), (mg / cnt).toFloat(), (mb / cnt).toFloat(), hsv)
            val h = hsv[0]
            val s = hsv[1]
            val v = hsv[2]

            // Start marker: purple cell with a '+' (checked before tiles;
            // a tile covering the start cell hides the marker and is
            // handled by the fingerprint/centre fallback below).
            if (h >= 240f && h <= 310f && s > 0.15f) {
                startRow = r
                startCol = c
                startConfidence = 0.95f
                continue
            }
            // The classic WWF board's centre marker is the same '+'
            // on PINK (measured mean hue 316, just past the purple
            // band). The pink band is admitted only with a plus-shaped
            // glyph — one component, roughly square, sparse fill —
            // which no bonus label (two glyphs, or one wide merged
            // glyph) and no measured cell of either layout matches.
            if (h > 310f && h <= 328f && s > 0.15f) {
                val sig = components(contrastInk(cell)).filter {
                    it.area >= 8 && it.height() >= 0.25 * cell.h &&
                        it.area.toDouble() / (it.width() * it.height()) >= 0.18
                }
                if (sig.size == 1) {
                    val g = sig[0]
                    val aspect = g.width().toDouble() / g.height()
                    val fill = g.area.toDouble() / (g.width() * g.height())
                    if (aspect in 0.7..1.45 && fill in 0.2..0.5) {
                        startRow = r
                        startCol = c
                        startConfidence = 0.95f
                        continue
                    }
                }
            }
            val ink = contrastInk(cell)
            val comps = components(ink)
            if (looksLikeTile(cell, comps)) {
                tile[r][c] = true
                val lr = readLetter(cell)
                if (lr.ok) {
                    boardArr[r][c] = lr.letter
                    tileConfArr[r][c] = lr.score
                    continue
                }
            }
            val fam = if (s >= 0.15f) bonusFamily(h, s) else ' '
            if (fam != ' ') {
                val fl = labelFirstLetter(cell)
                val b: Bonus
                val conf: Float
                if (fl != ' ') {
                    b = if (fam == 'L') {
                        if (fl == 'D') Bonus.DL else Bonus.TL
                    } else {
                        if (fl == 'D') Bonus.DW else Bonus.TW
                    }
                    conf = 0.9f
                } else {
                    b = if (fam == 'L') {
                        if (s < 0.55f || v > 0.72f) Bonus.DL else Bonus.TL
                    } else {
                        if (s < 0.35f) Bonus.DW else Bonus.TW
                    }
                    conf = 0.6f
                }
                bonusesArr[r][c] = b
                sourceArr[r][c] = BonusSource.DETECTED
                bonusConfArr[r][c] = conf
            }
        }
    }

    // Fingerprint cross-check: only when every visible bonus agrees.
    var fingerprintUsed = false
    var fingerprintName = ""
    var bestAgree = 0
    var bestDisagree = 0
    for (kl in KnownLayouts.LAYOUTS) {
        if (kl.size != n) continue
        var agree = 0
        var disagree = 0
        var extra = 0
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (sourceArr[r][c] != BonusSource.DETECTED) continue
                if (kl.bonuses[r][c] == Bonus.NONE) extra++
                else if (kl.bonuses[r][c] == bonusesArr[r][c]) agree++
                else disagree++
            }
        }
        if (agree > bestAgree) {
            bestAgree = agree
            bestDisagree = disagree
        }
        // Adopt the layout when nothing detected contradicts it and the
        // agreement is overwhelming. A couple of "extra" detections (a
        // bonus seen where the layout data has none) are tolerated when
        // agreement dominates them: layout data can omit a cell, while a
        // genuinely different layout would contradict the fingerprint on
        // many cells at once. Visible detections always win; in the
        // automatic pipeline the layout only fills cells the image
        // could not classify, and in the framed path it fills nothing.
        if (disagree == 0 && agree >= 8 && extra <= 2 && agree >= 6 * (extra + 1)) {
            if (fillFromFingerprint) {
                for (r in 0 until n) {
                    for (c in 0 until n) {
                        // Only tile-covered cells take the fingerprint's
                        // bonus: a visibly empty cell is positive evidence
                        // the layout does not apply there.
                        if (kl.bonuses[r][c] != Bonus.NONE &&
                            sourceArr[r][c] == BonusSource.NONE && tile[r][c]
                        ) {
                            bonusesArr[r][c] = kl.bonuses[r][c]
                            sourceArr[r][c] = BonusSource.FINGERPRINT
                            bonusConfArr[r][c] = 0.5f
                        }
                    }
                }
            }
            if (startRow < 0) {
                startRow = kl.startRow
                startCol = kl.startCol
                startConfidence = 0.7f
            }
            fingerprintUsed = true
            fingerprintName = kl.name
            break
        }
    }
    if (startRow < 0 && n % 2 == 1) {
        startRow = n / 2
        startCol = n / 2
        startConfidence = 0.4f
    }

    return CellRead(
        board = boardArr.map { String(it) },
        bonuses = bonusesArr.map { it.toList() },
        bonusSource = sourceArr.map { it.toList() },
        bonusConfidence = bonusConfArr.map { it.toList() },
        tileConfidence = tileConfArr.map { it.toList() },
        startRow = startRow,
        startCol = startCol,
        startConfidence = startConfidence,
        fingerprintUsed = fingerprintUsed,
        fingerprintName = fingerprintName,
        fingerprintAgree = bestAgree,
        fingerprintDisagree = bestDisagree,
    )
}

private fun assembleDetection(
    px: DoubleArray,
    py: DoubleArray,
    n: Int,
    boardScore: Double,
    cells: CellRead,
    rack: Triple<String, String, List<Float>>,
): Detection = Detection(
    ok = true,
    left = lround(px[0]),
    top = lround(py[0]),
    right = lround(px[n]),
    bottom = lround(py[n]),
    pitchX = (px[n] - px[0]) / n,
    pitchY = (py[n] - py[0]) / n,
    boardScore = boardScore,
    size = n,
    board = cells.board,
    bonuses = cells.bonuses,
    bonusSource = cells.bonusSource,
    bonusConfidence = cells.bonusConfidence,
    tileConfidence = cells.tileConfidence,
    startRow = cells.startRow,
    startCol = cells.startCol,
    startConfidence = cells.startConfidence,
    rack = rack.first,
    rackDisplay = rack.second,
    rackConfidence = rack.third,
    fingerprintUsed = cells.fingerprintUsed,
    fingerprintName = cells.fingerprintName,
    fingerprintAgree = cells.fingerprintAgree,
    fingerprintDisagree = cells.fingerprintDisagree,
)

/** The automatic rack search (stage 5), used by [detectBoard] only. */
private fun readAutoRack(
    f: FImage,
    px: DoubleArray,
    py: DoubleArray,
    n: Int,
): Triple<String, String, List<Float>> {
    val rack = StringBuilder()
    val rackDisplay = StringBuilder()
    val rackConfidence = ArrayList<Float>()
    for (t in rackTiles(f, px, py, n)) {
        val lr = readLetter(t)
        if (lr.ok) {
            rack.append(lr.letter)
            rackDisplay.append(lr.letter)
            rackConfidence.add(lr.score)
        } else {
            rackDisplay.append('?')
            rackConfidence.add(0f)
        }
    }
    return Triple(rack.toString(), rackDisplay.toString(), rackConfidence)
}

/**
 * Tile presence in one rack slot: a tile face is warm-coloured (the
 * same red-over-blue signature the automatic rack search keys on) and
 * fills the slot, while an empty slot shows the tray behind it. This
 * is what separates a BLANK tile (tile present, nothing printed) from
 * an EMPTY slot (no tile at all) — the glyph test alone cannot.
 */
private fun slotHasTile(crop: Crop): Boolean {
    if (crop.w <= 0 || crop.h <= 0) return false
    var warm = 0
    for (y in 0 until crop.h) {
        for (x in 0 until crop.w) {
            val r = crop.r(x, y)
            val b = crop.b(x, y)
            if (r - b > 30 && r > 120) warm++
        }
    }
    return warm.toDouble() / (crop.w * crop.h) >= 0.5
}

/** The three states of one rack slot (issue #50). */
enum class RackSlotState { LETTER, BLANK, EMPTY }

/**
 * One framed rack slot as read from the image. BLANK and EMPTY are
 * the reader's best guess from tile presence (a tile with no glyph
 * vs no tile at all); the app lets the user flip them before solving
 * (see [rackStrings] and [Detection.withRack]).
 */
data class RackSlot(
    val state: RackSlotState,
    /** Valid when state == LETTER. */
    val letter: Char = ' ',
    /** Classifier probability when state == LETTER, else 0. */
    val confidence: Float = 0f,
)

/**
 * Reads the seven slots of a user-framed rack rectangle. A rack
 * always has seven slots, each in one of three states, and the
 * reader keeps them distinct:
 *   - LETTER: a letter tile, read with the same classifier front-end
 *     as board tiles;
 *   - BLANK: a tile is present but nothing is printed on it — the
 *     solver's blank wildcard;
 *   - EMPTY: no tile in the slot.
 * So a rack with fewer than seven tiles reads as exactly the tiles
 * it has, never padded with inventions.
 */
private fun readRackSlotsF(f: FImage, rect: IntRect): List<RackSlot> {
    val slotW = (rect.right - rect.left) / 7.0
    val slotH = (rect.bottom - rect.top).toDouble()
    val out = ArrayList<RackSlot>(7)
    for (i in 0 until 7) {
        val x0 = rect.left + slotW * i
        val x1 = rect.left + slotW * (i + 1)
        // Inset more vertically than horizontally: a loosely framed
        // rack includes the tiles' top/bottom shadows (and whatever
        // bar sits under the rack), whose ink band can out-compete
        // the letter as the crop's largest component.
        val crop = cropRect(
            f,
            (x0 + slotW * 0.10).toInt(), (rect.top + slotH * 0.14).toInt(),
            (x1 - slotW * 0.10).toInt(), (rect.bottom - slotH * 0.14).toInt(),
        )
        if (!slotHasTile(crop)) {
            out.add(RackSlot(RackSlotState.EMPTY))
            continue
        }
        val lr = readLetter(crop)
        if (lr.ok) {
            out.add(RackSlot(RackSlotState.LETTER, lr.letter, lr.score))
        } else {
            // Tile present but nothing printed on it: a blank.
            out.add(RackSlot(RackSlotState.BLANK))
        }
    }
    return out
}

/** Public slot read for the app's rack-confirmation step (issue #50). */
fun readFramedRack(img: RasterImage, rackRect: IntRect): List<RackSlot> {
    if (img.width <= 0 || img.height <= 0 ||
        rackRect.right <= rackRect.left || rackRect.bottom <= rackRect.top
    ) {
        return List(7) { RackSlot(RackSlotState.EMPTY) }
    }
    return readRackSlotsF(toFloat(img), rackRect)
}

/**
 * The (solver rack, display rack) for a slot list: LETTER contributes
 * its letter to both, BLANK contributes '?' to both (the solver's
 * wildcard), EMPTY contributes only a '·' to the display.
 */
fun rackStrings(slots: List<RackSlot>): Pair<String, String> {
    val rack = StringBuilder()
    val display = StringBuilder()
    for (s in slots) {
        when (s.state) {
            RackSlotState.LETTER -> {
                rack.append(s.letter)
                display.append(s.letter)
            }
            RackSlotState.BLANK -> {
                rack.append('?')
                display.append('?')
            }
            RackSlotState.EMPTY -> display.append('·')
        }
    }
    return rack.toString() to display.toString()
}

private fun readRackSlots(f: FImage, rect: IntRect): Triple<String, String, List<Float>> {
    val slots = readRackSlotsF(f, rect)
    val (rack, display) = rackStrings(slots)
    return Triple(rack, display, slots.map { it.confidence })
}

/**
 * A copy of this detection with the rack replaced — how the app
 * applies the user's confirmed slot states (issue #50) after the
 * rack-confirmation step.
 */
fun Detection.withRack(rack: String, rackDisplay: String): Detection = copy(
    rack = rack,
    rackDisplay = rackDisplay,
    rackConfidence = List(rackDisplay.length) { i ->
        if (i < rackConfidence.size) rackConfidence[i] else 0f
    },
)

/** Runs the full automatic detection pipeline on a decoded image. */
fun detectBoard(img: RasterImage): Detection {
    if (img.width <= 0 || img.height <= 0) return Detection()
    val f = toFloat(img)
    val gr = computeGradients(f)
    val fit = findBoard(gr)
    if (!fit.ok) return Detection()
    val n = fit.cols.n
    val pv = profileX(gr, fit.rows.first.toInt(), (fit.rows.first + fit.rows.pitch * n).toInt())
    val ph = profileY(gr, fit.cols.first.toInt(), (fit.cols.first + fit.cols.pitch * n).toInt())
    val px = refineLines(pv, fit.cols)
    val py = refineLines(ph, fit.rows)
    val cells = classifyCells(f, px, py, n, fillFromFingerprint = true)
    return assembleDetection(px, py, n, fit.score, cells, readAutoRack(f, px, py, n))
}

/**
 * Manual-framing detection (issue #50): the board grid is the given
 * [boardRect] divided evenly by [size] — the find/count stages do not
 * run at all. (No line snapping: the grid is exactly the user's
 * rectangle divided by the size, and the framing UI's live grid
 * lines show precisely these lines, so what the user aligns is what
 * gets read.) Per-cell bonuses and tile letters are read exactly as in the
 * automatic pipeline; the rack is read from [rackRect] as seven
 * slots, or reported empty when [rackRect] is null (the user said
 * there is no rack). A known-layout fingerprint may still match as a
 * cross-check (Detection.fingerprintUsed/Name) but fills and
 * overrides nothing. Returns a failed Detection for an unusable
 * rectangle or size.
 */
fun detectFramed(
    img: RasterImage,
    boardRect: IntRect,
    size: Int,
    rackRect: IntRect?,
): Detection {
    if (img.width <= 0 || img.height <= 0) return Detection()
    if (size < 5 || size > 25) return Detection()
    val w = boardRect.right - boardRect.left
    val h = boardRect.bottom - boardRect.top
    if (w < size * 8 || h < size * 8) return Detection()
    if (boardRect.left < 0 || boardRect.top < 0 ||
        boardRect.right > img.width || boardRect.bottom > img.height
    ) {
        return Detection()
    }
    if (rackRect != null &&
        (rackRect.right <= rackRect.left || rackRect.bottom <= rackRect.top)
    ) {
        return Detection()
    }
    val f = toFloat(img)
    val px = DoubleArray(size + 1) { boardRect.left + w.toDouble() * it / size }
    val py = DoubleArray(size + 1) { boardRect.top + h.toDouble() * it / size }
    val cells = classifyCells(f, px, py, size, fillFromFingerprint = false)
    val rack = if (rackRect != null) {
        readRackSlots(f, rackRect)
    } else {
        Triple("", "", emptyList())
    }
    return assembleDetection(px, py, size, 0.0, cells, rack)
}
