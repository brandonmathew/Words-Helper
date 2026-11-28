#pragma once
#include "detect.h"
#include "solver.h"
#include <map>
#include <optional>
#include <string>
#include <vector>

namespace wordshelper {

// A game's scoring profile: letter values, bingo bonus, and how many
// tiles earn it. The detector reports which known layout a board matched
// (Detection::fingerprintName); the profile follows that match.
struct GameProfile {
    std::string name; // e.g. "Words With Friends"
    std::map<char, int> letterValues; // includes '?' = 0
    int bingoBonus = 0;
    int bingoTiles = 7;
};

// Picks the scoring profile for a detection: the matched known layout
// when there is one, otherwise a size-based fallback (15 -> Scrabble,
// anything else -> Words With Friends). The returned profile's name says
// what was assumed, so the UI can state it honestly.
GameProfile profileForDetection(const Detection& det);

// Loads a word-list file (one word per line, any case). Keeps entries of
// 2+ ASCII letters, uppercases and de-duplicates them. Returns false and
// sets `error` when the file cannot be read.
bool loadDictionaryFile(const std::string& path, std::vector<std::string>& words,
                        std::string& error);

// Builds the solver Problem for a detection under a profile and a
// dictionary. This is the one construction the app and the tests share.
Problem problemFromDetection(const Detection& det, const GameProfile& profile,
                             const std::vector<std::string>& dictionary);

enum class AnalysisStatus {
    Ok,             // a best move was found
    ImageLoadFailed,
    NoBoard,        // no board lattice found in the image
    NoDictionary,   // dictionary empty/unreadable: detection shown, no move
    NoRack,         // no readable rack tiles: cannot solve
    NoMove,         // solved, but no legal move exists
};

struct Analysis {
    AnalysisStatus status = AnalysisStatus::ImageLoadFailed;
    Detection detection;               // valid unless ImageLoadFailed/NoBoard
    GameProfile profile;               // valid when detection.ok
    std::optional<Move> move;          // set only when status == Ok
    int dictionaryWords = 0;
    int rackUnreadable = 0;            // rack slots with no readable letter
    std::string message;               // plain-language summary of the outcome
};

// Runs detect -> profile -> solve on an already decoded image. The
// dictionary may be empty (status NoDictionary) — detection results are
// still returned so the UI can show them.
Analysis analyzeImage(const Image& img, const std::vector<std::string>& dictionary);

// Loads the image from disk, then analyzeImage. A dictionary load failure
// is reported via status NoDictionary (with the detection still shown)
// rather than failing the whole analysis; `dictionaryPath` may be empty
// to skip solving entirely.
Analysis analyzeFile(const std::string& imagePath, const std::string& dictionaryPath);

} // namespace wordshelper
