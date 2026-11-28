#include "solver.h"

#include <algorithm>
#include <array>
#include <climits>
#include <functional>
#include <unordered_set>

namespace wordshelper {

bool ranksBefore(const Move& a, const Move& b) {
    if (a.score != b.score) return a.score > b.score;
    int da = (a.direction == "across") ? 0 : 1;
    int db = (b.direction == "across") ? 0 : 1;
    if (da != db) return da < db;
    if (a.word != b.word) return a.word < b.word;
    if (a.startRow != b.startRow) return a.startRow < b.startRow;
    return a.startCol < b.startCol;
}

namespace {

int letterValue(const Problem& p, char ch) {
    auto it = p.letterValues.find(ch);
    return it == p.letterValues.end() ? 0 : it->second;
}

int letterMult(const Problem& p, int r, int c) {
    Bonus b = p.bonuses[r][c];
    if (b == Bonus::DL) return 2;
    if (b == Bonus::TL) return 3;
    return 1;
}
int wordMult(const Problem& p, int r, int c) {
    Bonus b = p.bonuses[r][c];
    if (b == Bonus::DW) return 2;
    if (b == Bonus::TW) return 3;
    return 1;
}

bool occupied(const Problem& p, int r, int c) {
    return p.board[r][c] != '.';
}

// One candidate placement being scored.
struct Placement {
    const Problem& p;
    const std::unordered_set<std::string>& dict;
    std::string word;
    int dir; // 0 across, 1 down
    int sr, sc;
    // Indices (into word) of newly placed tiles, in order.
    std::vector<int> newIdx;
    // For each new tile, the precomputed perpendicular run:
    // letters of the run with the new tile's position marked; empty if len 1.
    struct CrossRun {
        std::string letters; // board letters; '?' = blank tile on board
        int tilePos = -1;    // position of the new tile within letters
        bool hasBoardBlank = false;
    };
    std::vector<CrossRun> crosses; // parallel to newIdx

    // Cross word dictionary check that tolerates board blanks ('?').
    bool crossWordOk(const CrossRun& run, char tileLetter) const {
        std::string w = run.letters;
        w[run.tilePos] = tileLetter;
        if (!run.hasBoardBlank) return dict.count(w) > 0;
        // Pattern match: '?' matches any single letter.
        for (const std::string& cand : dict) {
            if (cand.size() != w.size()) continue;
            bool ok = true;
            for (size_t i = 0; i < w.size(); ++i) {
                if (w[i] != '?' && w[i] != cand[i]) { ok = false; break; }
            }
            if (ok) return true;
        }
        return false;
    }

    // Score one full assignment. blank[i] says newIdx[i] was played from a
    // rack blank. Returns total score.
    int scoreAssignment(const std::vector<bool>& blank) const {
        int total = 0;
        // Main word.
        {
            long sum = 0;
            int wm = 1;
            std::vector<bool> isNew(word.size(), false);
            for (int idx : newIdx) isNew[idx] = true;
            for (size_t i = 0; i < word.size(); ++i) {
                int r = sr + (dir == 1 ? static_cast<int>(i) : 0);
                int c = sc + (dir == 0 ? static_cast<int>(i) : 0);
                if (!isNew[i]) {
                    char b = p.board[r][c];
                    sum += (b == '?') ? 0 : letterValue(p, word[i]);
                }
            }
            for (size_t k = 0; k < newIdx.size(); ++k) {
                int i = newIdx[k];
                int r = sr + (dir == 1 ? i : 0);
                int c = sc + (dir == 0 ? i : 0);
                if (!blank[k]) sum += static_cast<long>(letterValue(p, word[i])) * letterMult(p, r, c);
                wm *= wordMult(p, r, c);
            }
            total += static_cast<int>(sum * wm);
        }
        // Cross words.
        for (size_t k = 0; k < newIdx.size(); ++k) {
            const CrossRun& run = crosses[k];
            if (run.letters.empty()) continue;
            int i = newIdx[k];
            int r = sr + (dir == 1 ? i : 0);
            int c = sc + (dir == 0 ? i : 0);
            long sum = 0;
            for (size_t j = 0; j < run.letters.size(); ++j) {
                if (static_cast<int>(j) == run.tilePos) {
                    if (!blank[k]) sum += static_cast<long>(letterValue(p, word[i])) * letterMult(p, r, c);
                } else {
                    sum += (run.letters[j] == '?') ? 0 : letterValue(p, run.letters[j]);
                }
            }
            total += static_cast<int>(sum * wordMult(p, r, c));
        }
        if (static_cast<int>(newIdx.size()) == p.bingoTiles) total += p.bingoBonus;
        return total;
    }

    // Best score over all rack assignments, or INT_MIN if the rack cannot
    // supply the new tiles.
    int bestScore() const {
        std::array<int, 256> rackCount{};
        rackCount.fill(0);
        for (char ch : p.rack) rackCount[static_cast<unsigned char>(ch)]++;
        std::vector<bool> blank(newIdx.size(), false);
        int best = INT_MIN;
        // Depth-first assignment search: real tile first, then blank.
        std::function<void(size_t)> dfs = [&](size_t k) {
            if (k == newIdx.size()) {
                best = std::max(best, scoreAssignment(blank));
                return;
            }
            char need = word[newIdx[k]];
            unsigned char un = static_cast<unsigned char>(need);
            if (rackCount[un] > 0) {
                rackCount[un]--; blank[k] = false; dfs(k + 1); rackCount[un]++;
            }
            unsigned char qb = static_cast<unsigned char>('?');
            if (rackCount[qb] > 0) {
                rackCount[qb]--; blank[k] = true; dfs(k + 1); rackCount[qb]++;
            }
        };
        dfs(0);
        return best;
    }
};

} // namespace

std::optional<Move> findBestMove(const Problem& problem) {
    const Problem& p = problem;
    const int n = p.size;
    if (n <= 0 || static_cast<int>(p.board.size()) != n) return std::nullopt;

    std::unordered_set<std::string> dictSet;
    std::vector<std::string> dictWords;
    for (const std::string& w : p.dictionary) {
        if (w.size() >= 2 && dictSet.insert(w).second) dictWords.push_back(w);
    }

    bool boardEmpty = true;
    for (const auto& row : p.board)
        for (char ch : row)
            if (ch != '.') boardEmpty = false;

    std::optional<Move> best;

    for (int dir = 0; dir <= 1; ++dir) {
        int dr = (dir == 1) ? 1 : 0;
        int dc = (dir == 0) ? 1 : 0;
        int pr = dc; // perpendicular unit vector
        int pc = dr;
        for (const std::string& word : dictWords) {
            int len = static_cast<int>(word.size());
            if (len > n) continue;
            for (int sr = 0; sr < n; ++sr) {
                for (int sc = 0; sc < n; ++sc) {
                    int er = sr + dr * (len - 1);
                    int ec = sc + dc * (len - 1);
                    if (er >= n || ec >= n) continue;
                    // The main word must be the whole contiguous run: the
                    // cells just outside the span must be empty/off-board.
                    int br = sr - dr, bc = sc - dc;
                    if (br >= 0 && bc >= 0 && occupied(p, br, bc)) continue;
                    int ar = er + dr, ac = ec + dc;
                    if (ar < n && ac < n && occupied(p, ar, ac)) continue;

                    Placement pl{p, dictSet, word, dir, sr, sc, {}, {}};
                    bool ok = true;
                    bool coversBoard = false;
                    bool coversStart = false;
                    for (int i = 0; i < len; ++i) {
                        int r = sr + dr * i, c = sc + dc * i;
                        char b = p.board[r][c];
                        if (b == '.') {
                            pl.newIdx.push_back(i);
                        } else {
                            coversBoard = true;
                            if (b != '?' && b != word[i]) { ok = false; break; }
                        }
                        if (r == p.startRow && c == p.startCol) coversStart = true;
                    }
                    if (!ok) continue;
                    if (pl.newIdx.empty()) continue;
                    if (static_cast<int>(pl.newIdx.size()) > static_cast<int>(p.rack.size())) continue;

                    if (boardEmpty) {
                        if (!coversStart) continue;
                    } else if (!coversBoard) {
                        // Must place a tile orthogonally adjacent to a
                        // board tile.
                        bool adj = false;
                        for (int idx : pl.newIdx) {
                            int r = sr + dr * idx, c = sc + dc * idx;
                            const int offs[4][2] = {{-1,0},{1,0},{0,-1},{0,1}};
                            for (auto& o : offs) {
                                int nr = r + o[0], nc = c + o[1];
                                if (nr >= 0 && nr < n && nc >= 0 && nc < n && occupied(p, nr, nc)) adj = true;
                            }
                        }
                        if (!adj) continue;
                    }

                    // Cross-checks: build each new tile's perpendicular run.
                    for (int idx : pl.newIdx) {
                        int r = sr + dr * idx, c = sc + dc * idx;
                        int r0 = r, c0 = c;
                        while (r0 - pr >= 0 && c0 - pc >= 0 && occupied(p, r0 - pr, c0 - pc)) { r0 -= pr; c0 -= pc; }
                        int r1 = r, c1 = c;
                        while (r1 + pr < n && c1 + pc < n && occupied(p, r1 + pr, c1 + pc)) { r1 += pr; c1 += pc; }
                        int runLen = (pr != 0) ? (r1 - r0 + 1) : (c1 - c0 + 1);
                        Placement::CrossRun run;
                        if (runLen >= 2) {
                            run.tilePos = (pr != 0) ? (r - r0) : (c - c0);
                            for (int rr = r0, cc = c0;; rr += pr, cc += pc) {
                                if (rr == r && cc == c) run.letters += word[idx];
                                else {
                                    run.letters += p.board[rr][cc];
                                    if (p.board[rr][cc] == '?') run.hasBoardBlank = true;
                                }
                                if (rr == r1 && cc == c1) break;
                            }
                            if (!pl.crossWordOk(run, word[idx])) { ok = false; break; }
                        }
                        pl.crosses.push_back(run);
                    }
                    if (!ok) continue;

                    int score = pl.bestScore();
                    if (score == INT_MIN) continue; // rack cannot supply tiles

                    Move m;
                    m.word = word;
                    m.score = score;
                    m.direction = (dir == 0) ? "across" : "down";
                    m.startRow = sr; m.startCol = sc;
                    m.endRow = er; m.endCol = ec;
                    if (!best || ranksBefore(m, *best)) best = m;
                }
            }
        }
    }
    return best;
}

} // namespace wordshelper
