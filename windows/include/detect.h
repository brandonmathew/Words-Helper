#pragma once
#include "solver.h"
#include <cstdint>
#include <string>
#include <vector>

namespace wordshelper {

// A decoded RGB image (3 bytes per pixel, row-major).
struct Image {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgb;
};

// Loads PNG/JPEG via stb_image. Returns false on failure.
bool loadImage(const std::string& path, Image& out);

// Result of offline board detection: everything the solver needs (see
// shared/SPEC.md) plus per-field confidence. Bonus cells carry a source:
// detected from the cell's own colour/label, or filled from a known-layout
// fingerprint for cells a tile covers (see detect.cpp).
enum class BonusSource { None, Detected, Fingerprint };

struct Detection {
    bool ok = false;
    // Board rectangle in image pixels (outer edges of the outer cells).
    int left = 0, top = 0, right = 0, bottom = 0;
    double pitchX = 0, pitchY = 0;
    // Lattice verification score (higher = stronger grid fit).
    double boardScore = 0;

    int size = 0; // N
    std::vector<std::string> board; // '.' empty, 'A'-'Z' tile
    std::vector<std::vector<Bonus>> bonuses;
    std::vector<std::vector<BonusSource>> bonusSource;
    std::vector<std::vector<float>> bonusConfidence; // 0 when no bonus
    std::vector<std::vector<float>> tileConfidence;  // 0 when no tile

    int startRow = -1, startCol = -1;
    float startConfidence = 0;

    // Rack tiles left to right; '?' in rackDisplay marks a slot with no
    // readable letter (empty slot or an unreadable tile). `rack` holds the
    // letters only, ready for the solver.
    std::string rack;
    std::string rackDisplay;
    std::vector<float> rackConfidence;

    bool fingerprintUsed = false;
    std::string fingerprintName;
};

// Final letter decision for one tile glyph: the template-match winner,
// corrected by structural arbitration for the confusable letter pairs
// {S,B}, {C,O} and {O,P,Q,R} (see detect.cpp). scores are the per-letter
// best template IoU (index 0 = 'A'); stem, leg, hw and rightMid are
// structural features of the glyph measured on its own bounding box:
// left-stem row coverage, bottom-right leg ink fraction, height/width,
// and ink coverage of the middle rows in the right band. Exposed for
// unit tests.
char arbitrateLetter(const double scores[26], double stem, double leg,
                     double hw, double rightMid);

// Runs the full detection pipeline on a decoded image. Pure image
// processing; no file or OS access.
Detection detectBoard(const Image& img);

// Convenience: load + detect.
Detection detectBoardFromFile(const std::string& path);

} // namespace wordshelper
