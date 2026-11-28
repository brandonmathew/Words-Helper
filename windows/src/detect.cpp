// Offline board detection (Stage 2, Windows/C++).
//
// Pipeline, all derived from the image itself (no assumed board size,
// position, or bonus layout):
//   1. Locate the board: capped gradient profiles -> candidate grid
//      lattices per axis -> joint row/column lattice verification ->
//      per-line snapping to gradient peaks.
//   2. Classify each cell from its interior: start marker (purple '+'),
//      tile (one dominant glyph) vs bonus cell (colour family + the
//      printed DL/TL/DW/TW label's first letter) vs plain empty.
//   3. Read tile letters by template matching (glyph_templates.h).
//   4. Complete cells the image cannot show (tiles cover their bonus)
//      from a known-layout fingerprint when no visible bonus contradicts
//      it and agreement is overwhelming; otherwise leave them unknown.
//   5. Find the rack as a row of tile-coloured squares below the board
//      and read its letters the same way.
#include "detect.h"
#include "glyph_templates.h"
#include "known_layouts.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <numeric>
#include <queue>

#define STB_IMAGE_IMPLEMENTATION
#include "stb_image.h"

namespace wordshelper {

bool loadImage(const std::string& path, Image& out) {
    int w = 0, h = 0, comp = 0;
    uint8_t* data = stbi_load(path.c_str(), &w, &h, &comp, 3);
    if (!data) return false;
    out.width = w;
    out.height = h;
    out.rgb.assign(data, data + (size_t)w * h * 3);
    stbi_image_free(data);
    return true;
}

namespace {

// ---------------- basic image helpers ----------------

struct FImage { // float RGB, same layout as Image
    int w = 0, h = 0;
    std::vector<float> px;
    float r(int x, int y) const { return px[((size_t)y * w + x) * 3 + 0]; }
    float g(int x, int y) const { return px[((size_t)y * w + x) * 3 + 1]; }
    float b(int x, int y) const { return px[((size_t)y * w + x) * 3 + 2]; }
};

void toFloat(const Image& in, FImage& out) {
    out.w = in.width;
    out.h = in.height;
    out.px.resize(in.rgb.size());
    for (size_t i = 0; i < in.rgb.size(); ++i) out.px[i] = (float)in.rgb[i];
}

// HSV with h in degrees [0,360), s and v in [0,1]. Matches Python colorsys.
void rgbToHsv(float r, float g, float b, float& h, float& s, float& v) {
    r /= 255.f; g /= 255.f; b /= 255.f;
    float mx = std::max({r, g, b}), mn = std::min({r, g, b});
    v = mx;
    float d = mx - mn;
    s = (mx == 0.f) ? 0.f : d / mx;
    if (d == 0.f) { h = 0.f; return; }
    if (mx == r) h = 60.f * std::fmod((g - b) / d, 6.f);
    else if (mx == g) h = 60.f * ((b - r) / d + 2.f);
    else h = 60.f * ((r - g) / d + 4.f);
    if (h < 0.f) h += 360.f;
}

// ---------------- board location ----------------

// Capped absolute gradients: gx[y][x] = min(|gray[y][x]-gray[y][x-1]|, cap),
// first column 0; gy likewise along rows. Gray = mean of RGB.
struct Gradients {
    int w = 0, h = 0;
    std::vector<int> gx, gy;              // h*w each
    std::vector<long long> colPS, rowPS;  // prefix sums: (h+1)*w, h*(w+1)
};

Gradients computeGradients(const FImage& img) {
    Gradients gr;
    gr.w = img.w; gr.h = img.h;
    const int W = img.w, H = img.h;
    std::vector<float> gray((size_t)W * H);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x)
            gray[(size_t)y * W + x] = (img.r(x, y) + img.g(x, y) + img.b(x, y)) / 3.f;
    gr.gx.assign((size_t)W * H, 0);
    gr.gy.assign((size_t)W * H, 0);
    const float CAP = 40.f;
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            if (x > 0) {
                float d = std::fabs(gray[(size_t)y * W + x] - gray[(size_t)y * W + x - 1]);
                gr.gx[(size_t)y * W + x] = (int)std::min(d, CAP);
            }
            if (y > 0) {
                float d = std::fabs(gray[(size_t)y * W + x] - gray[(size_t)(y - 1) * W + x]);
                gr.gy[(size_t)y * W + x] = (int)std::min(d, CAP);
            }
        }
    }
    gr.colPS.assign((size_t)(H + 1) * W, 0);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x)
            gr.colPS[(size_t)(y + 1) * W + x] = gr.colPS[(size_t)y * W + x] + gr.gx[(size_t)y * W + x];
    gr.rowPS.assign((size_t)H * (W + 1), 0);
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x)
            gr.rowPS[(size_t)y * (W + 1) + x + 1] = gr.rowPS[(size_t)y * (W + 1) + x] + gr.gy[(size_t)y * W + x];
    return gr;
}

// Vertical-edge profile summed over rows [y0,y1).
std::vector<double> profileX(const Gradients& gr, int y0, int y1) {
    std::vector<double> p(gr.w, 0.0);
    y0 = std::max(0, y0); y1 = std::min(gr.h, y1);
    if (y1 <= y0) return p;
    for (int x = 0; x < gr.w; ++x)
        p[x] = (double)(gr.colPS[(size_t)y1 * gr.w + x] - gr.colPS[(size_t)y0 * gr.w + x]);
    return p;
}

// Horizontal-edge profile summed over cols [x0,x1).
std::vector<double> profileY(const Gradients& gr, int x0, int x1) {
    std::vector<double> p(gr.h, 0.0);
    x0 = std::max(0, x0); x1 = std::min(gr.w, x1);
    if (x1 <= x0) return p;
    for (int y = 0; y < gr.h; ++y)
        p[y] = (double)(gr.rowPS[(size_t)y * (gr.w + 1) + x1] - gr.rowPS[(size_t)y * (gr.w + 1) + x0]);
    return p;
}

double percentile(std::vector<double> v, double pct) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    double rank = pct / 100.0 * (double)(v.size() - 1);
    size_t lo = (size_t)std::floor(rank), hi = (size_t)std::ceil(rank);
    if (lo == hi) return v[lo];
    return v[lo] + (v[hi] - v[lo]) * (rank - (double)lo);
}

// Lattice line-quality statistic: the mean of the three weakest line
// values. A plain low percentile (this used to be the 15th) silently
// discards the weakest ~15% of a lattice's lines, which let a lattice
// extend past the board over unsupported lines — extra rows/columns
// whose lines sit on browser chrome or panel edges, or on nothing at
// all — and still score like the true board (issue #33: a 17x17 fit
// beat the true 15x15 by a single point while one of its lines had
// literally zero gradient). Averaging the three weakest values keeps
// tolerance for one genuinely weak line, while two unsupported lines
// collapse the score, whatever the board size.
double weakLineScore(const std::vector<double>& vals) {
    if (vals.empty()) return 0.0;
    std::vector<double> v = vals;
    std::sort(v.begin(), v.end());
    size_t k = std::min<size_t>(3, v.size());
    double sum = 0;
    for (size_t i = 0; i < k; ++i) sum += v[i];
    return sum / (double)k;
}

double lineVal(const std::vector<double>& p, double x) {
    int lo = std::max(0, (int)std::round(x) - 3);
    int hi = std::min((int)p.size(), (int)std::round(x) + 4);
    double best = 0;
    for (int i = lo; i < hi; ++i) best = std::max(best, p[i]);
    return best;
}

struct Lattice {
    double score = 0;
    double first = 0, pitch = 0;
    int n = 0;
};

std::vector<Lattice> findLattices(const std::vector<double>& p, double pmin = 22.0,
                                  double pmax = 115.0, size_t topk = 25) {
    std::vector<double> sorted = p;
    double thr = 0.15 * percentile(sorted, 99.5);
    std::vector<int> cand;
    for (int i = 2; i + 2 < (int)p.size(); ++i) {
        if (p[i] >= thr && p[i] >= p[i - 1] && p[i] >= p[i + 1] && p[i] >= p[i - 2] && p[i] >= p[i + 2])
            cand.push_back(i);
    }
    std::vector<Lattice> res;
    for (int a : cand) {
        for (int b : cand) {
            double D = (double)(b - a);
            if (D < 180) continue;
            for (int n = 5; n <= 25; ++n) {
                double pitch = D / n;
                if (pitch < pmin || pitch > pmax) continue;
                std::vector<double> vals;
                vals.reserve(n + 1);
                for (int k = 0; k <= n; ++k) vals.push_back(lineVal(p, a + pitch * k));
                double score = weakLineScore(vals) * (n + 1);
                res.push_back({score, (double)a, pitch, n});
            }
        }
    }
    std::sort(res.begin(), res.end(), [](const Lattice& A, const Lattice& B) { return A.score > B.score; });
    std::vector<Lattice> out;
    for (const Lattice& L : res) {
        bool dup = false;
        for (const Lattice& o : out) {
            if (std::fabs(L.first - o.first) <= 5 && std::fabs(L.pitch - o.pitch) <= 1.5 && L.n == o.n) { dup = true; break; }
        }
        if (!dup) out.push_back(L);
        if (out.size() >= topk) break;
    }
    return out;
}

struct BoardFit {
    bool ok = false;
    double score = 0;
    Lattice cols, rows;
};

BoardFit findBoard(const Gradients& gr) {
    std::vector<double> Pv = profileX(gr, 0, gr.h);
    std::vector<double> Ph = profileY(gr, 0, gr.w);
    std::vector<Lattice> cols = findLattices(Pv);
    std::vector<Lattice> rows = findLattices(Ph);
    BoardFit best;
    for (const Lattice& c : cols) {
        for (const Lattice& r : rows) {
            if (c.n != r.n) continue;
            double mp = (c.pitch + r.pitch) / 2;
            if (std::fabs(c.pitch - r.pitch) > 0.08 * mp) continue;
            double cs = c.pitch * c.n, rs = r.pitch * r.n;
            if (std::fabs(cs - rs) > 0.08 * (cs + rs) / 2) continue;
            std::vector<double> Pv2 = profileX(gr, (int)r.first, (int)(r.first + rs));
            std::vector<double> Ph2 = profileY(gr, (int)c.first, (int)(c.first + cs));
            std::vector<double> cv, rv;
            for (int k = 0; k <= c.n; ++k) cv.push_back(lineVal(Pv2, c.first + c.pitch * k));
            for (int k = 0; k <= r.n; ++k) rv.push_back(lineVal(Ph2, r.first + r.pitch * k));
            double vscore = weakLineScore(cv) + weakLineScore(rv);
            if (!best.ok || vscore > best.score) {
                best.ok = true; best.score = vscore; best.cols = c; best.rows = r;
            }
        }
    }
    return best;
}

// Snap each lattice line to the strongest profile value within +-0.3 pitch.
std::vector<double> refineLines(const std::vector<double>& p, const Lattice& L) {
    std::vector<double> pos;
    for (int k = 0; k <= L.n; ++k) {
        double x = L.first + L.pitch * k;
        int lo = std::max(0, (int)(x - L.pitch * 0.3));
        int hi = std::min((int)p.size(), (int)(x + L.pitch * 0.3) + 1);
        int best = lo;
        for (int i = lo; i < hi; ++i) if (p[i] > p[best]) best = i;
        pos.push_back((double)best);
    }
    return pos;
}

// ---------------- masks and components ----------------

struct Mask {
    int w = 0, h = 0;
    std::vector<char> a; // h*w, 1 = ink
    bool at(int x, int y) const { return a[(size_t)y * w + x] != 0; }
    int count() const { int s = 0; for (char c : a) s += c; return s; }
};

struct Component {
    Mask mask;         // same size as source, only this component
    int area = 0;
    int x0 = 0, y0 = 0, x1 = -1, y1 = -1; // inclusive bbox
    int width() const { return x1 - x0 + 1; }
    int height() const { return y1 - y0 + 1; }
    double fill() const { return height() && width() ? (double)area / (width() * height()) : 0.0; }
    double cx() const { return (x0 + x1) / 2.0; }
    double cy() const { return (y0 + y1) / 2.0; }
};

std::vector<Component> components(const Mask& m) {
    std::vector<Component> out;
    std::vector<char> seen(m.a.size(), 0);
    const int W = m.w, H = m.h;
    std::vector<int> stack;
    for (int sy = 0; sy < H; ++sy) {
        for (int sx = 0; sx < W; ++sx) {
            size_t s0 = (size_t)sy * W + sx;
            if (!m.a[s0] || seen[s0]) continue;
            Component c;
            c.mask.w = W; c.mask.h = H; c.mask.a.assign(m.a.size(), 0);
            c.x0 = c.x1 = sx; c.y0 = c.y1 = sy;
            stack.clear(); stack.push_back((int)s0); seen[s0] = 1;
            while (!stack.empty()) {
                int cur = stack.back(); stack.pop_back();
                int x = cur % W, y = cur / W;
                c.mask.a[cur] = 1; c.area++;
                c.x0 = std::min(c.x0, x); c.x1 = std::max(c.x1, x);
                c.y0 = std::min(c.y0, y); c.y1 = std::max(c.y1, y);
                const int dx[4] = {1, -1, 0, 0}, dy[4] = {0, 0, 1, -1};
                for (int d = 0; d < 4; ++d) {
                    int nx = x + dx[d], ny = y + dy[d];
                    if (nx < 0 || ny < 0 || nx >= W || ny >= H) continue;
                    size_t ni = (size_t)ny * W + nx;
                    if (m.a[ni] && !seen[ni]) { seen[ni] = 1; stack.push_back((int)ni); }
                }
            }
            out.push_back(std::move(c));
        }
    }
    return out;
}

void zeroFrame(Mask& m, int f) {
    for (int y = 0; y < m.h; ++y)
        for (int x = 0; x < m.w; ++x)
            if (x < f || y < f || x >= m.w - f || y >= m.h - f) m.a[(size_t)y * m.w + x] = 0;
}

Mask dilate(const Mask& m) {
    Mask out = m;
    for (int y = 0; y < m.h; ++y)
        for (int x = 0; x < m.w; ++x) {
            if (m.at(x, y)) continue;
            bool near = false;
            for (int dy = -1; dy <= 1 && !near; ++dy)
                for (int dx = -1; dx <= 1 && !near; ++dx) {
                    int nx = x + dx, ny = y + dy;
                    if (nx >= 0 && ny >= 0 && nx < m.w && ny < m.h && m.at(nx, ny)) near = true;
                }
            if (near) out.a[(size_t)y * m.w + x] = 1;
        }
    return out;
}

// A rectangular crop of the float image.
struct Crop {
    int w = 0, h = 0;
    std::vector<float> px; // RGB
    float r(int x, int y) const { return px[((size_t)y * w + x) * 3 + 0]; }
    float g(int x, int y) const { return px[((size_t)y * w + x) * 3 + 1]; }
    float b(int x, int y) const { return px[((size_t)y * w + x) * 3 + 2]; }
};

Crop cropRect(const FImage& img, int x0, int y0, int x1, int y1) {
    x0 = std::max(0, x0); y0 = std::max(0, y0);
    x1 = std::min(img.w, x1); y1 = std::min(img.h, y1);
    Crop c;
    c.w = std::max(0, x1 - x0); c.h = std::max(0, y1 - y0);
    c.px.resize((size_t)c.w * c.h * 3);
    for (int y = 0; y < c.h; ++y)
        for (int x = 0; x < c.w; ++x) {
            c.px[((size_t)y * c.w + x) * 3 + 0] = img.r(x0 + x, y0 + y);
            c.px[((size_t)y * c.w + x) * 3 + 1] = img.g(x0 + x, y0 + y);
            c.px[((size_t)y * c.w + x) * 3 + 2] = img.b(x0 + x, y0 + y);
        }
    return c;
}

// Contrast ink: pixels far in RGB from the crop's median colour. Catches
// dark letters on bright tiles, white letters on highlighted tiles, and
// white labels on coloured cells alike.
Mask contrastInk(const Crop& c, double thr = 75.0) {
    Mask m; m.w = c.w; m.h = c.h; m.a.assign((size_t)c.w * c.h, 0);
    if (c.w == 0 || c.h == 0) return m;
    std::vector<float> rs, gs, bs;
    rs.reserve((size_t)c.w * c.h); gs.reserve((size_t)c.w * c.h); bs.reserve((size_t)c.w * c.h);
    for (int y = 0; y < c.h; ++y)
        for (int x = 0; x < c.w; ++x) { rs.push_back(c.r(x, y)); gs.push_back(c.g(x, y)); bs.push_back(c.b(x, y)); }
    auto med = [](std::vector<float> v) {
        size_t n = v.size() / 2;
        std::nth_element(v.begin(), v.begin() + n, v.end());
        return (double)v[n];
    };
    double mr = med(rs), mg = med(gs), mb = med(bs);
    for (int y = 0; y < c.h; ++y)
        for (int x = 0; x < c.w; ++x) {
            double dr = c.r(x, y) - mr, dg = c.g(x, y) - mg, db = c.b(x, y) - mb;
            if (std::sqrt(dr * dr + dg * dg + db * db) > thr) m.a[(size_t)y * c.w + x] = 1;
        }
    zeroFrame(m, 1);
    return m;
}

// ---------------- glyph normalisation + OCR ----------------

// Fit the mask's ink bbox into a 48x48 canvas preserving aspect (bilinear
// resample, ink threshold at 100/255) - the same normalisation the
// templates in glyph_templates.h were generated with.
Mask normalizeGlyph(const Mask& m) {
    Mask out; out.w = 48; out.h = 48; out.a.assign(48 * 48, 0);
    int x0 = m.w, y0 = m.h, x1 = -1, y1 = -1;
    for (int y = 0; y < m.h; ++y)
        for (int x = 0; x < m.w; ++x)
            if (m.at(x, y)) { x0 = std::min(x0, x); x1 = std::max(x1, x); y0 = std::min(y0, y); y1 = std::max(y1, y); }
    if (x1 < 0) return out;
    int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
    double scale = std::min(48.0 / bh, 48.0 / bw);
    int nh = std::max(1, (int)std::lround(bh * scale));
    int nw = std::max(1, (int)std::lround(bw * scale));
    int oy = (48 - nh) / 2, ox = (48 - nw) / 2;
    for (int j = 0; j < nh; ++j) {
        for (int i = 0; i < nw; ++i) {
            // bilinear sample of the source bbox
            double sx = (i + 0.5) * bw / nw - 0.5;
            double sy = (j + 0.5) * bh / nh - 0.5;
            int ix = (int)std::floor(sx), iy = (int)std::floor(sy);
            double fx = sx - ix, fy = sy - iy;
            double val = 0;
            for (int dy = 0; dy <= 1; ++dy)
                for (int dx = 0; dx <= 1; ++dx) {
                    int cx = std::min(bw - 1, std::max(0, ix + dx));
                    int cy = std::min(bh - 1, std::max(0, iy + dy));
                    double wgt = (dx ? fx : 1 - fx) * (dy ? fy : 1 - fy);
                    val += wgt * (m.at(x0 + cx, y0 + cy) ? 255.0 : 0.0);
                }
            if (val > 100.0) out.a[(size_t)(oy + j) * 48 + (ox + i)] = 1;
        }
    }
    return out;
}

double maskIou(const Mask& a, const uint64_t rows[48]) {
    long inter = 0, uni = 0;
    for (int y = 0; y < 48; ++y) {
        uint64_t t = rows[y];
        for (int x = 0; x < 48; ++x) {
            bool av = a.at(x, y);
            bool bv = (t >> (47 - x)) & 1ULL;
            if (av && bv) inter++;
            if (av || bv) uni++;
        }
    }
    return uni ? (double)inter / (double)uni : 0.0;
}

struct LetterRead {
    bool ok = false;
    char letter = 0;
    float score = 0; // best IoU
};

// Reads one tile glyph: the largest contrast-ink component of the crop.
LetterRead readLetter(const Crop& crop) {
    LetterRead out;
    Mask ink = contrastInk(crop);
    std::vector<Component> comps = components(ink);
    if (comps.empty()) return out;
    const Component* best = &comps[0];
    for (const Component& c : comps) if (c.area > best->area) best = &c;
    if (best->area < 0.02 * crop.w * crop.h) return out;
    Mask nm = normalizeGlyph(best->mask);
    double scores[26] = {0};
    for (const auto& t : glyph_templates::kGlyphTemplates) {
        double s = maskIou(nm, t.rows);
        int idx = t.letter - 'A';
        if (s > scores[idx]) scores[idx] = s;
    }
    // Structural features of the glyph, measured on its own bounding
    // box. The arbitration in arbitrateLetter decides the confusable
    // pairs from these, because small or anti-aliased glyphs - and tile
    // fonts outside the template set - blur the template scores
    // together.
    const Component& g = *best;
    int bw = g.width(), bh = g.height();
    int bandW = std::max(1, (int)std::lround(bw * 0.18));
    int stemRows = 0;
    for (int y = g.y0; y <= g.y1; ++y) {
        bool any = false;
        for (int x = g.x0; x < g.x0 + bandW && !any; ++x) any = g.mask.at(x, y);
        stemRows += any ? 1 : 0;
    }
    double stem = bh ? (double)stemRows / (double)bh : 0.0;
    int ly = g.y0 + (int)(bh * 0.78), lx = g.x0 + (int)(bw * 0.45);
    long legInk = 0, legArea = 0;
    for (int y = ly; y <= g.y1; ++y)
        for (int x = lx; x <= g.x1; ++x) { legArea++; if (g.mask.at(x, y)) legInk++; }
    double leg = legArea ? (double)legInk / (double)legArea : 0.0;
    double hw = bw ? (double)bh / (double)bw : 1.0;
    int ry0 = g.y0 + (int)(bh * 0.35), ry1 = g.y0 + (int)(bh * 0.65);
    int bandX = g.x1 - bandW + 1;
    int midRows = 0, midHit = 0;
    for (int y = ry0; y <= ry1; ++y) {
        ++midRows;
        bool any = false;
        for (int x = bandX; x <= g.x1 && !any; ++x) any = g.mask.at(x, y);
        midHit += any ? 1 : 0;
    }
    double rightMid = midRows ? (double)midHit / (double)midRows : 0.0;
    char letter = arbitrateLetter(scores, stem, leg, hw, rightMid);
    out.ok = true;
    out.letter = letter;
    out.score = (float)scores[letter - 'A'];
    return out;
}

// ---------------- bonus label reading ----------------

// Whiteness mask: bonus labels are near-white text on a coloured cell.
Mask whitenessInk(const Crop& c) {
    Mask m; m.w = c.w; m.h = c.h; m.a.assign((size_t)c.w * c.h, 0);
    if (c.w == 0 || c.h == 0) return m;
    std::vector<double> vals;
    vals.reserve((size_t)c.w * c.h);
    std::vector<float> wmin((size_t)c.w * c.h);
    double sum = 0;
    for (int y = 0; y < c.h; ++y)
        for (int x = 0; x < c.w; ++x) {
            float w = std::min({c.r(x, y), c.g(x, y), c.b(x, y)});
            wmin[(size_t)y * c.w + x] = w;
            vals.push_back(w);
            sum += w;
        }
    double mean = sum / vals.size();
    double thr = mean + 0.5 * (percentile(vals, 99) - mean);
    for (size_t i = 0; i < wmin.size(); ++i) if (wmin[i] > thr) m.a[i] = 1;
    return m;
}

// Label glyphs: components that look like printed letters (tall, solid),
// largest first by area, returned left to right. Border-gloss artefacts
// are thin or hollow and fail the height/fill filters.
std::vector<Component> labelGlyphs(const Crop& cell, bool dilateFirst) {
    Mask m = whitenessInk(cell);
    if (dilateFirst) m = dilate(m);
    zeroFrame(m, 2);
    std::vector<Component> comps = components(m);
    std::vector<Component> keep;
    for (const Component& c : comps) {
        if (c.area < 8) continue;
        if (c.height() < 0.25 * cell.h) continue;
        if (c.fill() < 0.18) continue;
        keep.push_back(c);
    }
    if (keep.empty()) return keep;
    int maxa = 0;
    for (const Component& c : keep) maxa = std::max(maxa, c.area);
    std::vector<Component> big;
    for (const Component& c : keep) if (c.area >= 0.3 * maxa) big.push_back(c);
    std::sort(big.begin(), big.end(), [](const Component& A, const Component& B) { return A.x0 < B.x0; });
    // A component much wider than tall is two glyphs merged: split at the
    // column-projection valley in its middle half.
    std::vector<Component> out;
    for (const Component& c : big) {
        if (c.width() > 1.25 * c.height()) {
            std::vector<int> colsum(c.width(), 0);
            for (int y = c.y0; y <= c.y1; ++y)
                for (int x = c.x0; x <= c.x1; ++x)
                    if (c.mask.at(x, y)) colsum[x - c.x0]++;
            int lo = c.width() / 4, hi = 3 * c.width() / 4, valley = lo;
            for (int i = lo; i < hi; ++i) if (colsum[i] < colsum[valley]) valley = i;
            int vx = c.x0 + valley;
            Component left, right;
            for (Component* part : {&left, &right}) {
                part->mask.w = c.mask.w; part->mask.h = c.mask.h;
                part->mask.a.assign(c.mask.a.size(), 0);
                part->x0 = c.mask.w; part->y0 = c.mask.h; part->x1 = -1; part->y1 = -1;
            }
            for (int y = c.y0; y <= c.y1; ++y)
                for (int x = c.x0; x <= c.x1; ++x) {
                    if (!c.mask.at(x, y)) continue;
                    Component& part = (x < vx) ? left : right;
                    part.mask.a[(size_t)y * part.mask.w + x] = 1;
                    part.area++;
                    part.x0 = std::min(part.x0, x); part.x1 = std::max(part.x1, x);
                    part.y0 = std::min(part.y0, y); part.y1 = std::max(part.y1, y);
                }
            if (left.area > 8 && right.area > 8) { out.push_back(left); out.push_back(right); continue; }
        }
        out.push_back(c);
    }
    return out;
}

// Horizontal ink span across the glyph's middle band, as a fraction of
// its width. D's bowl spans wide (~1.0); T's stem is narrow (~0.35).
double midspan(const Component& g) {
    int h = g.height(), w = g.width();
    int r0 = g.y0 + (int)(h * 0.35), r1 = g.y0 + (int)(h * 0.65);
    int lo = w, hi = -1;
    for (int y = r0; y <= r1; ++y)
        for (int x = g.x0; x <= g.x1; ++x)
            if (g.mask.at(x, y)) { lo = std::min(lo, x - g.x0); hi = std::max(hi, x - g.x0); }
    if (hi < 0) return 0.0;
    return (double)(hi - lo + 1) / w;
}

// First letter of the printed bonus label: 'D' or 'T', or 0 if unreadable.
char labelFirstLetter(const Crop& cell) {
    for (bool dil : {false, true}) {
        std::vector<Component> gs = labelGlyphs(cell, dil);
        if (!gs.empty()) return midspan(gs[0]) > 0.58 ? 'D' : 'T';
    }
    return 0;
}

// Bonus colour family: letter multipliers (DL/TL) vs word multipliers
// (DW/TW), from hue alone; the label then decides D vs T inside it.
char bonusFamily(float h, float s) {
    if (h >= 55 && h <= 165) return 'L';   // green
    if (h >= 175 && h <= 245) return 'L';  // blue
    if (h >= 12 && h <= 50 && s > 0.4f) return 'W'; // orange
    if (h >= 325 || h <= 14) return 'W';   // red / pink
    return 0;
}

// ---------------- structural tile test ----------------

// A cell holds a tile when its contrast ink is one dominant, centred
// glyph. Bonus labels instead form a pair of similar glyphs (or one wide
// merged pair); neighbour-tile spill sits at the crop edge and fails the
// centring test.
bool looksLikeTile(const Crop& cell, const std::vector<Component>& comps) {
    std::vector<const Component*> sig;
    for (const Component& c : comps) {
        if (c.area < 8) continue;
        if (c.height() < 0.25 * cell.h) continue;
        if (c.fill() < 0.18) continue;
        sig.push_back(&c);
    }
    if (sig.empty()) return false;
    const Component* big = sig[0];
    for (const Component* c : sig) if (c->area > big->area) big = c;
    if (big->height() < 0.38 * cell.h) return false;
    // Wide glyphs: a tile W is genuinely wider than tall (aspect ~1.4)
    // but stands at full tile-letter height; a merged bonus-label pair
    // is wider still and only label height.
    double aspect = (double)big->width() / big->height();
    if (aspect > 1.7) return false;
    if (aspect > 1.3 && big->height() < 0.48 * cell.h) return false;
    double cx = big->cx() / cell.w, cy = big->cy() / cell.h;
    if (cx < 0.25 || cx > 0.75 || cy < 0.25 || cy > 0.75) return false;
    for (const Component* c : sig) {
        if (c == big) continue;
        if (c->area >= 0.5 * big->area && c->height() >= 0.7 * big->height()) return false; // label pair
    }
    return true;
}

// ---------------- rack ----------------

std::vector<std::pair<Crop, float>> rackTiles(const FImage& img, const std::vector<double>& px,
                                              const std::vector<double>& py, int n) {
    std::vector<std::pair<Crop, float>> out;
    double pitchX = (px[n] - px[0]) / n, pitchY = (py[n] - py[0]) / n;
    double pitch = (pitchX + pitchY) / 2;
    double boardW = px[n] - px[0];
    int x0 = std::max(0, (int)(px[0] - 0.15 * boardW));
    int x1 = std::min(img.w, (int)(px[n] + 0.15 * boardW));
    int y0 = (int)(py[n] + 0.1 * pitch);
    int y1 = std::min(img.h, (int)(py[n] + 4.2 * pitch));
    if (y1 <= y0 || x1 <= x0) return out;
    // Warm tile colours: red channel clearly above blue.
    Mask warm; warm.w = x1 - x0; warm.h = y1 - y0; warm.a.assign((size_t)warm.w * warm.h, 0);
    for (int y = 0; y < warm.h; ++y)
        for (int x = 0; x < warm.w; ++x) {
            float r = img.r(x0 + x, y0 + y), b = img.b(x0 + x, y0 + y);
            if (r - b > 30 && r > 120) warm.a[(size_t)y * warm.w + x] = 1;
        }
    struct Box { int x0, y0, x1, y1; double yc; };
    std::vector<Box> boxes;
    for (const Component& c : components(warm)) {
        int w = c.width(), h = c.height();
        if (w < 0.55 * pitch || w > 2.3 * pitch || h < 0.55 * pitch || h > 2.3 * pitch) continue;
        double ar = (double)w / h;
        if (ar < 0.65 || ar > 1.5) continue;
        if (c.fill() < 0.7) continue;
        boxes.push_back({c.x0 + x0, c.y0 + y0, c.x1 + x0, c.y1 + y0, (c.y0 + c.y1) / 2.0 + y0});
    }
    std::sort(boxes.begin(), boxes.end(), [](const Box& A, const Box& B) { return A.yc < B.yc; });
    std::vector<std::vector<Box>> clusters;
    for (const Box& b : boxes) {
        if (!clusters.empty()) {
            double mean = 0;
            for (const Box& u : clusters.back()) mean += u.yc;
            mean /= clusters.back().size();
            if (std::fabs(b.yc - mean) < 0.5 * pitch) { clusters.back().push_back(b); continue; }
        }
        clusters.push_back({b});
    }
    if (clusters.empty()) return out;
    const std::vector<Box>* best = &clusters[0];
    for (const auto& cl : clusters) {
        auto key = [](const std::vector<Box>& v) {
            double area = 0;
            for (const Box& b : v) area += (double)(b.x1 - b.x0) * (b.y1 - b.y0);
            return std::make_pair(v.size(), area);
        };
        if (key(cl) > key(*best)) best = &cl;
    }
    std::vector<Box> row = *best;
    std::sort(row.begin(), row.end(), [](const Box& A, const Box& B) { return A.x0 < B.x0; });
    for (const Box& b : row) {
        int w = b.x1 - b.x0, h = b.y1 - b.y0;
        Crop tile = cropRect(img, (int)(b.x0 + 0.10 * w), (int)(b.y0 + 0.10 * h),
                             (int)(b.x1 - 0.10 * w), (int)(b.y1 - 0.10 * h));
        out.push_back({std::move(tile), 0.f});
    }
    return out;
}

} // namespace

// ---------------- letter arbitration ----------------

// Decides the final letter from the template scores plus the glyph's
// structural features. Template matching alone confuses letter pairs
// whose shapes converge in a tile font outside the template set
// (issue #25: a PlayScrabble S matched the B templates better than its
// own, and its C matched O better than C). The structural features
// below separate those pairs on every glyph measured - all template
// glyphs and every tile of the real frames - with a wide margin, and
// each rule only fires when the pair's template scores are close, so
// a clear template win is trusted as-is.
char arbitrateLetter(const double scores[26], double stem, double leg,
                     double hw, double rightMid) {
    int bi = 0;
    for (int i = 1; i < 26; ++i) if (scores[i] > scores[bi]) bi = i;
    char letter = (char)('A' + bi);
    auto within = [&](char ch, double win) { return scores[ch - 'A'] >= scores[bi] - win; };
    // {S, B}: B carries a straight stem down the whole left edge, so
    // every glyph row has ink in the left band (coverage 1.00 for every
    // template B and every measured real B); S is two curves and never
    // reaches that (0.59-0.80 measured). The stem decides.
    if ((letter == 'S' || letter == 'B') && within(letter == 'S' ? 'B' : 'S', 0.12)) {
        letter = stem >= 0.90 ? 'B' : 'S';
    }
    // {C, O}: O is a closed ring, so its middle rows always carry ink
    // in the right band (1.00 for every template O and every measured
    // real O); C is open on the right (0.00 for every template C, 0.43
    // for the measured real C whose template scores favoured O). An
    // in-between value is ambiguous (a G, say) and keeps the winner.
    if ((letter == 'C' || letter == 'O') && within(letter == 'C' ? 'O' : 'C', 0.12)) {
        if (rightMid <= 0.55) letter = 'C';
        else if (rightMid >= 0.85) letter = 'O';
    }
    // {O, P, Q, R}: decided by structural features of the glyph itself:
    //   - left-stem coverage: P and R carry a straight stem down the
    //     left edge, so nearly every glyph row has ink in the left band;
    //     the curved bowls of O and Q touch the band far less.
    //   - leg-strip ink (bottom rows, right of centre): R's leg lands
    //     there; P's lower right is empty.
    //   - height/width: Q's tail drops below its bowl, making the glyph
    //     measurably taller for its width than O.
    // Arbitration only chooses among set members whose template scores
    // are close to the winner's: a clear template win (an exact-font
    // glyph) is trusted as-is.
    if (letter == 'O' || letter == 'P' || letter == 'Q' || letter == 'R') {
        auto close = [&](char ch) { return scores[ch - 'A'] >= scores[bi] - 0.06; };
        char decided;
        if (stem >= 0.90) decided = leg < 0.15 ? 'P' : 'R';
        else decided = (hw >= 1.24 && stem <= 0.85) ? 'Q' : 'O';
        if (decided != letter && close(decided)) letter = decided;
    }
    return letter;
}

// ---------------- main entry ----------------

Detection detectBoard(const Image& img) {
    Detection det;
    if (img.width <= 0 || img.height <= 0) return det;
    FImage f;
    toFloat(img, f);
    Gradients gr = computeGradients(f);
    BoardFit fit = findBoard(gr);
    if (!fit.ok) return det;
    const int n = fit.cols.n;
    std::vector<double> Pv = profileX(gr, (int)fit.rows.first, (int)(fit.rows.first + fit.rows.pitch * n));
    std::vector<double> Ph = profileY(gr, (int)fit.cols.first, (int)(fit.cols.first + fit.cols.pitch * n));
    std::vector<double> px = refineLines(Pv, fit.cols);
    std::vector<double> py = refineLines(Ph, fit.rows);
    double pitchX = (px[n] - px[0]) / n, pitchY = (py[n] - py[0]) / n;

    det.ok = true;
    det.size = n;
    det.left = (int)std::lround(px[0]);
    det.top = (int)std::lround(py[0]);
    det.right = (int)std::lround(px[n]);
    det.bottom = (int)std::lround(py[n]);
    det.pitchX = pitchX;
    det.pitchY = pitchY;
    det.boardScore = fit.score;
    det.board.assign(n, std::string(n, '.'));
    det.bonuses.assign(n, std::vector<Bonus>(n, Bonus::None));
    det.bonusSource.assign(n, std::vector<BonusSource>(n, BonusSource::None));
    det.bonusConfidence.assign(n, std::vector<float>(n, 0.f));
    det.tileConfidence.assign(n, std::vector<float>(n, 0.f));
    // Cells covered by a tile: the only cells whose bonus the image
    // cannot show, and therefore the only cells a fingerprint may fill.
    std::vector<std::vector<char>> tile(n, std::vector<char>(n, 0));

    for (int r = 0; r < n; ++r) {
        for (int c = 0; c < n; ++c) {
            Crop cell = cropRect(f, (int)(px[c] + pitchX * 0.13), (int)(py[r] + pitchY * 0.13),
                                 (int)(px[c + 1] - pitchX * 0.13), (int)(py[r + 1] - pitchY * 0.13));
            if (cell.w <= 0 || cell.h <= 0) continue;
            double mr = 0, mg = 0, mb = 0;
            for (int y = 0; y < cell.h; ++y)
                for (int x = 0; x < cell.w; ++x) { mr += cell.r(x, y); mg += cell.g(x, y); mb += cell.b(x, y); }
            double cnt = (double)cell.w * cell.h;
            float h, s, v;
            rgbToHsv((float)(mr / cnt), (float)(mg / cnt), (float)(mb / cnt), h, s, v);

            // Start marker: purple cell with a '+' (checked before tiles;
            // a tile covering the start cell hides the marker and is
            // handled by the fingerprint/centre fallback below).
            if (h >= 240 && h <= 310 && s > 0.15f) {
                det.startRow = r; det.startCol = c; det.startConfidence = 0.95f;
                continue;
            }
            Mask ink = contrastInk(cell);
            std::vector<Component> comps = components(ink);
            if (looksLikeTile(cell, comps)) {
                tile[r][c] = 1;
                LetterRead lr = readLetter(cell);
                if (lr.ok) {
                    det.board[r][c] = lr.letter;
                    det.tileConfidence[r][c] = lr.score;
                    continue;
                }
            }
            char fam = (s >= 0.15f) ? bonusFamily(h, s) : 0;
            if (fam) {
                char fl = labelFirstLetter(cell);
                Bonus b;
                float conf;
                if (fl) {
                    b = (fam == 'L') ? (fl == 'D' ? Bonus::DL : Bonus::TL)
                                     : (fl == 'D' ? Bonus::DW : Bonus::TW);
                    conf = 0.9f;
                } else {
                    b = (fam == 'L') ? ((s < 0.55f || v > 0.72f) ? Bonus::DL : Bonus::TL)
                                     : (s < 0.35f ? Bonus::DW : Bonus::TW);
                    conf = 0.6f;
                }
                det.bonuses[r][c] = b;
                det.bonusSource[r][c] = BonusSource::Detected;
                det.bonusConfidence[r][c] = conf;
            }
        }
    }

    // Fingerprint completion: only when every visible bonus agrees.
    for (const KnownLayout& kl : knownLayouts()) {
        if (kl.size != n) continue;
        int agree = 0, disagree = 0, extra = 0;
        for (int r = 0; r < n; ++r)
            for (int c = 0; c < n; ++c) {
                if (det.bonusSource[r][c] != BonusSource::Detected) continue;
                if (kl.bonuses[r][c] == Bonus::None) extra++;
                else if (kl.bonuses[r][c] == det.bonuses[r][c]) agree++;
                else disagree++;
            }
        // Adopt the layout when nothing detected contradicts it and the
        // agreement is overwhelming. A couple of "extra" detections (a
        // bonus seen where the layout data has none) are tolerated when
        // agreement dominates them: layout data can omit a cell, while a
        // genuinely different layout would contradict the fingerprint on
        // many cells at once. Visible detections always win; the layout
        // only fills cells the image could not classify.
        if (disagree == 0 && agree >= 8 && extra <= 2 && agree >= 6 * (extra + 1)) {
            for (int r = 0; r < n; ++r)
                for (int c = 0; c < n; ++c) {
                    // Only tile-covered cells take the fingerprint's
                    // bonus: a visibly empty cell is positive evidence
                    // the layout does not apply there.
                    if (kl.bonuses[r][c] != Bonus::None && det.bonusSource[r][c] == BonusSource::None &&
                        tile[r][c]) {
                        det.bonuses[r][c] = kl.bonuses[r][c];
                        det.bonusSource[r][c] = BonusSource::Fingerprint;
                        det.bonusConfidence[r][c] = 0.5f;
                    }
                }
            if (det.startRow < 0) {
                det.startRow = kl.startRow; det.startCol = kl.startCol;
                det.startConfidence = 0.7f;
            }
            det.fingerprintUsed = true;
            det.fingerprintName = kl.name;
            break;
        }
    }
    if (det.startRow < 0 && n % 2 == 1) {
        det.startRow = n / 2; det.startCol = n / 2;
        det.startConfidence = 0.4f;
    }

    // Rack.
    std::vector<std::pair<Crop, float>> tiles = rackTiles(f, px, py, n);
    for (auto& t : tiles) {
        LetterRead lr = readLetter(t.first);
        if (lr.ok) {
            det.rack.push_back(lr.letter);
            det.rackDisplay.push_back(lr.letter);
            det.rackConfidence.push_back(lr.score);
        } else {
            det.rackDisplay.push_back('?');
            det.rackConfidence.push_back(0.f);
        }
    }
    return det;
}

Detection detectBoardFromFile(const std::string& path) {
    Image img;
    if (!loadImage(path, img)) return Detection{};
    return detectBoard(img);
}

} // namespace wordshelper
