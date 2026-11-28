// Offline detection harness (Stage 2): runs the detector on an image
// file and prints the transcription as JSON. With --vectors/--vector it
// also builds a solver Problem from the DETECTED board (borrowing only
// the game profile - letter values, bingo, dictionary - from the named
// shared vector), solves it, and verifies the move with the independent
// checker from the test suite.
//
//   WordsHelperDetect <image> [--vectors shared/vectors.json --vector <id>]
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

#include "checker.h"
#include "detect.h"
#include "json.h"

using namespace wordshelper;

namespace {

const char* bonusName(Bonus b) {
    switch (b) {
        case Bonus::DL: return "DL";
        case Bonus::TL: return "TL";
        case Bonus::DW: return "DW";
        case Bonus::TW: return "TW";
        default: return "None";
    }
}

std::string readFile(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

void printTranscription(const Detection& d) {
    std::cout << "{\n  \"detected\": " << (d.ok ? "true" : "false");
    if (!d.ok) { std::cout << "\n}\n"; return; }
    std::cout << ",\n  \"boardRect\": [" << d.left << ", " << d.top << ", " << d.right << ", " << d.bottom << "]";
    std::cout << ",\n  \"size\": " << d.size;
    std::cout << ",\n  \"pitch\": [" << d.pitchX << ", " << d.pitchY << "]";
    std::cout << ",\n  \"boardScore\": " << d.boardScore;
    std::cout << ",\n  \"start\": [" << d.startRow << ", " << d.startCol << "]";
    std::cout << ",\n  \"startConfidence\": " << d.startConfidence;
    std::cout << ",\n  \"fingerprintUsed\": " << (d.fingerprintUsed ? "true" : "false");
    if (d.fingerprintUsed) std::cout << ",\n  \"fingerprint\": \"" << d.fingerprintName << "\"";
    std::cout << ",\n  \"board\": [";
    for (int r = 0; r < d.size; ++r) {
        if (r) std::cout << ", ";
        std::cout << "\"" << d.board[r] << "\"";
    }
    std::cout << "]";
    std::cout << ",\n  \"bonuses\": [";
    bool first = true;
    for (int r = 0; r < d.size; ++r)
        for (int c = 0; c < d.size; ++c) {
            if (d.bonuses[r][c] == Bonus::None) continue;
            if (!first) std::cout << ", ";
            first = false;
            std::cout << "{\"row\": " << r << ", \"col\": " << c << ", \"type\": \"" << bonusName(d.bonuses[r][c])
                      << "\", \"source\": \"" << (d.bonusSource[r][c] == BonusSource::Fingerprint ? "fingerprint" : "detected")
                      << "\", \"confidence\": " << d.bonusConfidence[r][c] << "}";
        }
    std::cout << "]";
    std::cout << ",\n  \"tileConfidence\": {";
    first = true;
    for (int r = 0; r < d.size; ++r)
        for (int c = 0; c < d.size; ++c) {
            if (d.board[r][c] == '.') continue;
            if (!first) std::cout << ", ";
            first = false;
            std::cout << "\"" << r << "," << c << "\": " << d.tileConfidence[r][c];
        }
    std::cout << "}";
    std::cout << ",\n  \"rack\": \"" << d.rack << "\"";
    std::cout << ",\n  \"rackDisplay\": \"" << d.rackDisplay << "\"";
    std::cout << ",\n  \"rackConfidence\": [";
    for (size_t i = 0; i < d.rackConfidence.size(); ++i) {
        if (i) std::cout << ", ";
        std::cout << d.rackConfidence[i];
    }
    std::cout << "]\n}\n";
}

// Builds a solver Problem from the detection, borrowing the game profile
// (letterValues, bingoBonus, bingoTiles, dictionary) from a shared vector.
bool solveDetected(const Detection& d, const JsonValue& vec) {
    Problem p;
    p.size = d.size;
    p.bonuses = d.bonuses;
    p.startRow = d.startRow;
    p.startCol = d.startCol;
    if (const JsonValue* lv = vec.find("letterValues"))
        for (auto& kv : lv->object) p.letterValues[kv.first.empty() ? '?' : kv.first[0]] = kv.second.asInt();
    p.bingoBonus = vec.find("bingoBonus") ? vec.find("bingoBonus")->asInt() : 0;
    p.bingoTiles = vec.find("bingoTiles") ? vec.find("bingoTiles")->asInt() : 7;
    p.board = d.board;
    p.rack = d.rack;
    if (const JsonValue* dict = vec.find("dictionary"))
        for (const JsonValue& w : dict->array) p.dictionary.push_back(w.asString());

    std::optional<Move> m = findBestMove(p);
    std::cout << "\"solverMove\": ";
    if (!m) {
        std::cout << "null\n";
        return true;
    }
    std::string err;
    bool legal = verifyMove(p, *m, &err);
    std::cout << "{\"word\": \"" << m->word << "\", \"score\": " << m->score
              << ", \"direction\": \"" << m->direction << "\", \"start\": [" << m->startRow << ", " << m->startCol
              << "], \"end\": [" << m->endRow << ", " << m->endCol << "], \"legal\": " << (legal ? "true" : "false");
    if (!legal) std::cout << ", \"verifyError\": \"" << err << "\"";
    std::cout << "}\n";
    return legal;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "usage: WordsHelperDetect <image> [--vectors <vectors.json> --vector <id>]\n";
        return 2;
    }
    std::string imagePath = argv[1], vectorsPath, vectorId;
    for (int i = 2; i + 1 < argc; i += 2) {
        std::string k = argv[i];
        if (k == "--vectors") vectorsPath = argv[i + 1];
        else if (k == "--vector") vectorId = argv[i + 1];
    }
    Detection d = detectBoardFromFile(imagePath);
    printTranscription(d);
    if (!d.ok) return 1;
    if (!vectorsPath.empty() && !vectorId.empty()) {
        std::string err;
        JsonValue root = parseJson(readFile(vectorsPath), &err);
        const JsonValue* vec = nullptr;
        if (const JsonValue* arr = root.find("vectors"))
            for (const JsonValue& v : arr->array)
                if (v.find("id") && v.find("id")->asString() == vectorId) vec = &v;
        if (!vec) {
            std::cerr << "vector not found: " << vectorId << "\n";
            return 2;
        }
        return solveDetected(d, *vec) ? 0 : 1;
    }
    return 0;
}
