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
    // Which bundled dictionary belongs to this game: "scrabble" or
    // "wwf" (see DictionarySet).
    std::string dictionaryId;
    // True when the game was inferred (board size) rather than matched
    // to a known layout, so the UI can say the profile — and with it
    // the dictionary — was assumed.
    bool assumed = false;
};

// Picks the scoring profile for a detection: the matched known layout
// when there is one, otherwise a size-based fallback (15 -> Scrabble,
// 11 -> Words With Friends, any other size -> Scrabble, the general
// fallback). Assumed profiles are flagged via GameProfile::assumed.
GameProfile profileForDetection(const Detection& det);

// The two bundled per-game word lists. Each game validates words
// against its own list, so the app loads both and the analysis picks
// the one matching the detected game (see shared/DICTIONARY.md for
// provenance). Either may be empty if its file was not found.
struct DictionarySet {
    std::vector<std::string> scrabble; // NASPA NWL2023
    std::vector<std::string> wwf;      // Words With Friends list
};

// Display name of a bundled dictionary ("scrabble" / "wwf"), for the
// result panel: a suggestion must say which list produced it.
std::string dictionaryDisplayName(const std::string& dictionaryId);

// The word list in `set` belonging to the given profile's game.
const std::vector<std::string>& dictionaryForProfile(const DictionarySet& set,
                                                     const GameProfile& profile);

// Parses word-list text (one word per line, any case). Keeps entries of
// 2+ ASCII letters, uppercases and de-duplicates them. Returns false and
// sets `error` when the text holds no usable words. This is the one
// parser behind both loadDictionaryFile and the embedded dictionaries.
bool parseDictionaryText(const std::string& text, std::vector<std::string>& words,
                         std::string& error);

// Loads a word-list file (one word per line, any case) via
// parseDictionaryText. Returns false and sets `error` when the file
// cannot be read.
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
    NoDictionary,   // no dictionary loaded: detection shown, no move
    NoRack,         // no readable rack tiles: cannot solve
    NoMove,         // solved, but no legal move exists
};

struct Analysis {
    AnalysisStatus status = AnalysisStatus::ImageLoadFailed;
    Detection detection;               // valid unless ImageLoadFailed/NoBoard
    GameProfile profile;               // valid when detection.ok
    std::optional<Move> move;          // set only when status == Ok
    int dictionaryWords = 0;           // size of the list actually used
    std::string dictionaryId;          // "scrabble"/"wwf": list actually used
    std::string dictionaryName;        // display name of the list used
    // True when the profile's own list was missing and the other
    // game's list was used instead; the UI states this honestly.
    bool dictionaryFallback = false;
    int rackUnreadable = 0;            // rack slots with no readable letter
    std::string message;               // plain-language summary of the outcome
};

// Runs detect -> profile -> solve on an already decoded image. The
// dictionary matching the detected game is picked from `dicts`; if
// that list is empty but the other game's is loaded, the other list
// is used and flagged (Analysis::dictionaryFallback). If neither is
// loaded the status is NoDictionary — detection results are still
// returned so the UI can show them.
Analysis analyzeImage(const Image& img, const DictionarySet& dicts);

// Loads the image from disk, then analyzeImage.
Analysis analyzeFile(const std::string& imagePath, const DictionarySet& dicts);

} // namespace wordshelper
