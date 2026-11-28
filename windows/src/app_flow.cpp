// App flow (Stage 2 app integration): the detect -> profile -> solve
// path the Windows GUI calls, factored out of the window code so CI
// tests exercise exactly what the app runs (see tests/app_flow_tests.cpp).
#include "app_flow.h"

#include <algorithm>
#include <cctype>
#include <fstream>
#include <set>
#include <sstream>

namespace wordshelper {

namespace {

GameProfile wwfProfile() {
    GameProfile p;
    p.name = "Words With Friends";
    p.dictionaryId = "wwf";
    p.letterValues = {{'A', 1}, {'B', 4}, {'C', 4}, {'D', 2}, {'E', 1}, {'F', 4},
                      {'G', 3}, {'H', 3}, {'I', 1}, {'J', 10}, {'K', 5}, {'L', 2},
                      {'M', 4}, {'N', 2}, {'O', 1}, {'P', 4}, {'Q', 10}, {'R', 1},
                      {'S', 1}, {'T', 1}, {'U', 2}, {'V', 5}, {'W', 4}, {'X', 8},
                      {'Y', 3}, {'Z', 10}, {'?', 0}};
    p.bingoBonus = 35;
    p.bingoTiles = 7;
    return p;
}

GameProfile scrabbleProfile() {
    GameProfile p;
    p.name = "Scrabble";
    p.dictionaryId = "scrabble";
    p.letterValues = {{'A', 1}, {'B', 3}, {'C', 3}, {'D', 2}, {'E', 1}, {'F', 4},
                      {'G', 2}, {'H', 4}, {'I', 1}, {'J', 8}, {'K', 5}, {'L', 1},
                      {'M', 3}, {'N', 1}, {'O', 1}, {'P', 3}, {'Q', 10}, {'R', 1},
                      {'S', 1}, {'T', 1}, {'U', 1}, {'V', 4}, {'W', 4}, {'X', 8},
                      {'Y', 4}, {'Z', 10}, {'?', 0}};
    p.bingoBonus = 50;
    p.bingoTiles = 7;
    return p;
}

} // namespace

GameProfile profileForDetection(const Detection& det) {
    if (det.fingerprintUsed) {
        if (det.fingerprintName.find("Words With Friends") != std::string::npos)
            return wwfProfile();
        if (det.fingerprintName.find("Scrabble") != std::string::npos)
            return scrabbleProfile();
    }
    // No layout match: fall back by size, flagged as assumed. 15x15 is
    // the standard Scrabble board; the 11x11 board is Words With
    // Friends. Any other size is an unknown game: fall back to
    // Scrabble, the general default.
    GameProfile p = scrabbleProfile();
    if (det.size == 11) p = wwfProfile();
    p.assumed = true;
    return p;
}

std::string dictionaryDisplayName(const std::string& dictionaryId) {
    if (dictionaryId == "wwf") return "Words With Friends (community list)";
    return "Scrabble (NASPA NWL2023)";
}

const std::vector<std::string>& dictionaryForProfile(const DictionarySet& set,
                                                     const GameProfile& profile) {
    return profile.dictionaryId == "wwf" ? set.wwf : set.scrabble;
}

bool parseDictionaryText(const std::string& text, std::vector<std::string>& words,
                         std::string& error) {
    std::set<std::string> seen;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        // Trim surrounding whitespace (including a CR from CRLF files),
        // then keep the line only if it is purely letters.
        size_t b = line.find_first_not_of(" \t\r\n\f\v");
        if (b == std::string::npos) continue;
        size_t e = line.find_last_not_of(" \t\r\n\f\v");
        std::string w;
        bool ok = true;
        for (size_t i = b; i <= e; ++i) {
            unsigned char u = static_cast<unsigned char>(line[i]);
            if (!std::isalpha(u)) { ok = false; break; }
            w.push_back(static_cast<char>(std::toupper(u)));
        }
        if (ok && w.size() >= 2) seen.insert(w);
    }
    if (seen.empty()) {
        error = "dictionary text has no usable words";
        return false;
    }
    words.assign(seen.begin(), seen.end());
    return true;
}

bool loadDictionaryFile(const std::string& path, std::vector<std::string>& words,
                        std::string& error) {
    std::ifstream in(path, std::ios::binary);
    if (!in) {
        error = "cannot open dictionary file: " + path;
        return false;
    }
    std::ostringstream ss;
    ss << in.rdbuf();
    if (!parseDictionaryText(ss.str(), words, error)) {
        error = "dictionary file has no usable words: " + path;
        return false;
    }
    return true;
}

Problem problemFromDetection(const Detection& det, const GameProfile& profile,
                             const std::vector<std::string>& dictionary) {
    Problem p;
    p.size = det.size;
    p.bonuses = det.bonuses;
    p.startRow = det.startRow;
    p.startCol = det.startCol;
    p.letterValues = profile.letterValues;
    p.bingoBonus = profile.bingoBonus;
    p.bingoTiles = profile.bingoTiles;
    p.board = det.board;
    p.rack = det.rack;
    p.dictionary = dictionary;
    return p;
}

Analysis analyzeImage(const Image& img, const DictionarySet& dicts) {
    Analysis a;
    a.detection = detectBoard(img);
    if (!a.detection.ok) {
        a.status = AnalysisStatus::NoBoard;
        a.message = "No board could be found in this image.";
        return a;
    }
    const Detection& d = a.detection;
    a.profile = profileForDetection(d);
    for (char ch : d.rackDisplay)
        if (ch == '?') ++a.rackUnreadable;
    // Pick the word list for the detected game. If that list is
    // missing but the other game's is loaded, use it and flag the
    // substitution so the UI can state it honestly.
    const std::vector<std::string>* dictionary = &dictionaryForProfile(dicts, a.profile);
    a.dictionaryId = a.profile.dictionaryId;
    if (dictionary->empty()) {
        const std::vector<std::string>& other =
            a.profile.dictionaryId == "wwf" ? dicts.scrabble : dicts.wwf;
        if (!other.empty()) {
            dictionary = &other;
            a.dictionaryId = a.profile.dictionaryId == "wwf" ? "scrabble" : "wwf";
            a.dictionaryFallback = true;
        }
    }
    a.dictionaryName = dictionaryDisplayName(a.dictionaryId);
    a.dictionaryWords = static_cast<int>(dictionary->size());
    if (dictionary->empty()) {
        a.status = AnalysisStatus::NoDictionary;
        a.message = "Board detected, but no dictionary is loaded, so no move can be suggested.";
        return a;
    }
    if (d.rack.empty()) {
        a.status = AnalysisStatus::NoRack;
        a.message = "Board detected, but none of the rack tiles could be read, so no move can be suggested.";
        return a;
    }
    Problem p = problemFromDetection(d, a.profile, *dictionary);
    a.move = findBestMove(p);
    if (!a.move) {
        a.status = AnalysisStatus::NoMove;
        a.message = "No legal move exists for this board and rack.";
        return a;
    }
    a.status = AnalysisStatus::Ok;
    std::ostringstream ss;
    ss << "Best move: " << a.move->word << " for " << a.move->score << " points.";
    a.message = ss.str();
    return a;
}

Analysis analyzeFile(const std::string& imagePath, const DictionarySet& dicts) {
    Image img;
    if (!loadImage(imagePath, img)) {
        Analysis a;
        a.status = AnalysisStatus::ImageLoadFailed;
        a.message = "That file could not be loaded as an image.";
        return a;
    }
    return analyzeImage(img, dicts);
}

} // namespace wordshelper
