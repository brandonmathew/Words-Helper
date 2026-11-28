#include "checker.h"

#include <algorithm>
#include <array>
#include <climits>
#include <set>

namespace wordshelper {
namespace {

int valueOf(const Problem& p, char ch) {
    auto it = p.letterValues.find(ch);
    return it == p.letterValues.end() ? 0 : it->second;
}
int lmult(const Problem& p, int r, int c) {
    Bonus b = p.bonuses[r][c];
    return b == Bonus::DL ? 2 : b == Bonus::TL ? 3 : 1;
}
int wmult(const Problem& p, int r, int c) {
    Bonus b = p.bonuses[r][c];
    return b == Bonus::DW ? 2 : b == Bonus::TW ? 3 : 1;
}

// Dictionary membership where '?' in the candidate matches any letter
// (a blank tile already on the board whose letter is not recorded).
bool inDict(const std::set<std::string>& dict, const std::string& w) {
    if (w.find('?') == std::string::npos) return dict.count(w) > 0;
    for (const std::string& d : dict) {
        if (d.size() != w.size()) continue;
        bool ok = true;
        for (size_t i = 0; i < w.size(); ++i)
            if (w[i] != '?' && w[i] != d[i]) { ok = false; break; }
        if (ok) return true;
    }
    return false;
}

} // namespace

bool verifyMove(const Problem& p, const Move& m, std::string* error) {
    auto fail = [&](const std::string& msg) {
        if (error) *error = msg;
        return false;
    };
    const int n = p.size;
    if (m.direction != "across" && m.direction != "down") return fail("bad direction");
    bool across = m.direction == "across";
    int len = static_cast<int>(m.word.size());
    if (len < 2) return fail("main word shorter than 2");
    int er = m.startRow + (across ? 0 : len - 1);
    int ec = m.startCol + (across ? len - 1 : 0);
    if (er != m.endRow || ec != m.endCol) return fail("end does not match word length");
    if (m.startRow < 0 || m.startCol < 0 || er >= n || ec >= n) return fail("out of bounds");

    std::set<std::string> dict(p.dictionary.begin(), p.dictionary.end());
    if (!dict.count(m.word)) return fail("main word not in dictionary");

    // Resulting grid + placed cells.
    std::vector<std::string> grid = p.board;
    struct Placed { int r, c; char letter; };
    std::vector<Placed> placed;
    bool coversBoard = false, coversStart = false;
    for (int i = 0; i < len; ++i) {
        int r = m.startRow + (across ? 0 : i);
        int c = m.startCol + (across ? i : 0);
        char b = p.board[r][c];
        if (b == '.') {
            placed.push_back({r, c, m.word[i]});
            grid[r][c] = m.word[i];
        } else {
            coversBoard = true;
            if (b != '?' && b != m.word[i]) return fail("word disagrees with board tile");
            if (b == '?') grid[r][c] = m.word[i];
        }
        if (r == p.startRow && c == p.startCol) coversStart = true;
    }
    if (placed.empty()) return fail("places no tiles");
    if (static_cast<int>(placed.size()) > static_cast<int>(p.rack.size()))
        return fail("places more tiles than the rack holds");

    // The span must be the full contiguous run in the resulting grid.
    int br = m.startRow - (across ? 0 : 1), bc = m.startCol - (across ? 1 : 0);
    if (br >= 0 && bc >= 0 && p.board[br][bc] != '.') return fail("run extends before start");
    int ar = er + (across ? 0 : 1), ac = ec + (across ? 1 : 0);
    if (ar < n && ac < n && p.board[ar][ac] != '.') return fail("run extends past end");

    bool boardEmpty = true;
    for (auto& row : p.board) for (char ch : row) if (ch != '.') boardEmpty = false;
    if (boardEmpty) {
        if (!coversStart) return fail("empty-board move does not cover start");
    } else if (!coversBoard) {
        bool adj = false;
        for (auto& pl : placed) {
            const int offs[4][2] = {{-1,0},{1,0},{0,-1},{0,1}};
            for (auto& o : offs) {
                int nr = pl.r + o[0], nc = pl.c + o[1];
                if (nr >= 0 && nr < n && nc >= 0 && nc < n && p.board[nr][nc] != '.') adj = true;
            }
        }
        if (!adj) return fail("move does not connect to the board");
    }

    // Rack feasibility + score, over every choice of which placed tiles
    // were played from rack blanks (subsets), independently of the
    // solver's own assignment search.
    std::array<int, 256> rackCount{};
    rackCount.fill(0);
    for (char ch : p.rack) rackCount[static_cast<unsigned char>(ch)]++;
    int blanksAvail = rackCount[static_cast<unsigned char>('?')];
    int k = static_cast<int>(placed.size());

    // Cross words from the resulting grid (checked once; membership does
    // not depend on blank assignment).
    struct CrossInfo { std::string word; int placedIdx; int r, c; };
    std::vector<CrossInfo> crosses;
    for (int i = 0; i < k; ++i) {
        int r = placed[i].r, c = placed[i].c;
        int dr = across ? 1 : 0, dc = across ? 0 : 1;
        int r0 = r, c0 = c;
        while (r0 - dr >= 0 && c0 - dc >= 0 && grid[r0 - dr][c0 - dc] != '.') { r0 -= dr; c0 -= dc; }
        int r1 = r, c1 = c;
        while (r1 + dr < n && c1 + dc < n && grid[r1 + dr][c1 + dc] != '.') { r1 += dr; c1 += dc; }
        int runLen = dr ? (r1 - r0 + 1) : (c1 - c0 + 1);
        if (runLen < 2) continue;
        std::string w;
        for (int rr = r0, cc = c0;; rr += dr, cc += dc) {
            // A pre-existing blank tile keeps its unknown letter.
            w += (p.board[rr][cc] == '?' && !(rr == r && cc == c)) ? '?' : grid[rr][cc];
            if (rr == r1 && cc == c1) break;
        }
        if (!inDict(dict, w)) return fail("cross word not in dictionary: " + w);
        crosses.push_back({w, i, r, c});
    }

    int bestScore = INT_MIN;
    // Enumerate subsets of placed tiles treated as blank-played.
    for (int mask = 0; mask < (1 << k); ++mask) {
        int blanksUsed = 0;
        std::array<int, 256> need{};
        need.fill(0);
        for (int i = 0; i < k; ++i) {
            if (mask & (1 << i)) blanksUsed++;
            else need[static_cast<unsigned char>(placed[i].letter)]++;
        }
        if (blanksUsed > blanksAvail) continue;
        bool feasible = true;
        for (int ch = 0; ch < 256; ++ch)
            if (need[ch] > rackCount[ch]) feasible = false;
        if (!feasible) continue;

        auto isBlankPlayed = [&](int idx) { return (mask & (1 << idx)) != 0; };
        std::array<int, 2> dummy{};
        (void)dummy;
        // Main word score.
        long sum = 0;
        int wm = 1;
        std::vector<int> placedAt(len, -1);
        for (int i = 0; i < k; ++i) {
            int idx = across ? (placed[i].c - m.startCol) : (placed[i].r - m.startRow);
            placedAt[idx] = i;
        }
        for (int i = 0; i < len; ++i) {
            int r = m.startRow + (across ? 0 : i);
            int c = m.startCol + (across ? i : 0);
            if (placedAt[i] < 0) {
                sum += (p.board[r][c] == '?') ? 0 : valueOf(p, m.word[i]);
            } else {
                if (!isBlankPlayed(placedAt[i]))
                    sum += static_cast<long>(valueOf(p, m.word[i])) * lmult(p, r, c);
                wm *= wmult(p, r, c);
            }
        }
        long total = sum * wm;
        // Cross word scores.
        for (auto& ci : crosses) {
            long cs = 0;
            int dr = across ? 1 : 0, dc = across ? 0 : 1;
            int r0 = ci.r, c0 = ci.c;
            while (r0 - dr >= 0 && c0 - dc >= 0 && grid[r0 - dr][c0 - dc] != '.') { r0 -= dr; c0 -= dc; }
            int r1 = ci.r, c1 = ci.c;
            while (r1 + dr < n && c1 + dc < n && grid[r1 + dr][c1 + dc] != '.') { r1 += dr; c1 += dc; }
            for (int rr = r0, cc = c0;; rr += dr, cc += dc) {
                if (rr == ci.r && cc == ci.c) {
                    if (!isBlankPlayed(ci.placedIdx))
                        cs += static_cast<long>(valueOf(p, grid[rr][cc])) * lmult(p, rr, cc);
                } else {
                    cs += (p.board[rr][cc] == '?') ? 0 : valueOf(p, grid[rr][cc]);
                }
                if (rr == r1 && cc == c1) break;
            }
            total += cs * wmult(p, ci.r, ci.c);
        }
        if (k == p.bingoTiles) total += p.bingoBonus;
        bestScore = std::max(bestScore, static_cast<int>(total));
    }
    if (bestScore == INT_MIN) return fail("rack cannot supply the placed tiles");
    if (bestScore != m.score)
        return fail("score disagreement: move claims " + std::to_string(m.score) +
                    ", checker recomputes " + std::to_string(bestScore));
    return true;
}

} // namespace wordshelper
