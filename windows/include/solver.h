#pragma once
#include <map>
#include <optional>
#include <string>
#include <vector>

namespace wordshelper {

enum class Bonus { None, DL, TL, DW, TW };

struct Problem {
    int size = 0;
    // bonuses[row][col]
    std::vector<std::vector<Bonus>> bonuses;
    int startRow = 0;
    int startCol = 0;
    std::map<char, int> letterValues; // includes '?' = 0
    int bingoBonus = 0;
    int bingoTiles = 7;
    std::vector<std::string> board; // '.' empty, 'A'-'Z' tile, '?' blank on board
    std::string rack;               // '?' = blank wildcard
    std::vector<std::string> dictionary;
};

struct Move {
    std::string word;
    int score = 0;
    std::string direction; // "across" or "down"
    int startRow = 0;
    int startCol = 0;
    int endRow = 0;
    int endCol = 0;
};

// Returns the single best move per SPEC.md, or std::nullopt when no legal
// move exists. Tie-breaking: score desc, across before down, word asc,
// start row asc, start col asc.
std::optional<Move> findBestMove(const Problem& problem);

// Strict weak ordering used for tie-breaking: returns true if a ranks
// before b. Exposed for tests.
bool ranksBefore(const Move& a, const Move& b);

} // namespace wordshelper
