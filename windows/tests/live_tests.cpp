// Live-mode tests (Stage 3): the coordinate mapping the capture and
// overlay code uses (image space -> client space -> screen space,
// including DPI-style scaling), the board signature, the
// change/settle tracking that decides when the live loop solves, and
// the captured-frame conversion the live path feeds the detector.
//
//   live_tests [fixtures-dir]
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

#include "json.h"
#include "live.h"

namespace {

using namespace wordshelper;

int g_failures = 0;
int g_passes = 0;

void check(bool ok, const std::string& what) {
    if (ok) { ++g_passes; std::cout << "PASS " << what << "\n"; }
    else { ++g_failures; std::cout << "FAIL " << what << "\n"; }
}

bool near(double a, double b) { return std::fabs(a - b) < 1e-9; }

void checkRect(const RectD& r, double x0, double y0, double x1, double y1,
               const std::string& what) {
    check(near(r.x0, x0) && near(r.y0, y0) && near(r.x1, x1) && near(r.y1, y1), what);
}

Detection sampleDetection() {
    Detection d;
    d.ok = true;
    d.left = 100; d.top = 50; d.right = 650; d.bottom = 600;
    d.pitchX = 50; d.pitchY = 50;
    d.size = 11;
    d.board.assign(11, std::string(11, '.'));
    d.board[5] = ".....CATS..";
    d.rack = "KOUDTIA";
    return d;
}

std::string readFile(const std::filesystem::path& path) {
    std::ifstream in(path, std::ios::binary);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

// The live capture path, end to end minus the OS call: pack a loaded
// image's pixels into DIB form (bytes [B,G,R,A] per pixel), convert
// with imageFromBgra exactly as captureWindowClient does, and require
// the detector to read the result exactly. This is the regression test
// for the beta.5 live failure, where the conversion swapped red and
// blue and the rack's warm-colour search found no tiles at all.
void runCapturePathFixture(const std::filesystem::path& jsonPath) {
    std::string err;
    JsonValue truth = parseJson(readFile(jsonPath), &err);
    std::string id = truth.find("id")->asString();
    std::filesystem::path imgPath = jsonPath;
    imgPath.replace_extension(".png");
    Image img;
    check(loadImage(imgPath.string(), img), id + " (capture path): image loads");
    if (img.width <= 0) return;
    std::vector<uint32_t> dib(static_cast<size_t>(img.width) * img.height);
    for (size_t i = 0; i < dib.size(); ++i) {
        uint32_t r = img.rgb[3 * i], g = img.rgb[3 * i + 1], b = img.rgb[3 * i + 2];
        dib[i] = 0xFF000000u | (r << 16) | (g << 8) | b;
    }
    Image frame = imageFromBgra(dib.data(), img.width, img.height);
    check(frame.rgb == img.rgb, id + " (capture path): conversion round-trips the pixels");
    Detection d = detectBoard(frame);
    check(d.ok, id + " (capture path): board located");
    if (!d.ok) return;
    int n = truth.find("size")->asInt();
    check(d.size == n, id + " (capture path): size");
    bool boardOk = true;
    const JsonValue* board = truth.find("board");
    for (int r = 0; r < n && boardOk; ++r)
        if (d.board[r] != board->array[r].asString()) boardOk = false;
    check(boardOk, id + " (capture path): board letters");
    check(d.rack == truth.find("rack")->asString(), id + " (capture path): rack letters");
    check(d.rackDisplay == truth.find("rackDisplay")->asString(), id + " (capture path): rack slots");
}

} // namespace

int main(int argc, char** argv) {
    Detection det = sampleDetection();

    // Image-space geometry comes straight from the detection.
    checkRect(boardRectImage(det), 100, 50, 650, 600, "board rect in image space");
    checkRect(cellRectImage(det, 2, 3), 250, 150, 300, 200, "cell rect in image space");
    checkRect(cellRectImage(det, 0, 0), 100, 50, 150, 100, "first cell in image space");
    checkRect(cellRectImage(det, 10, 10), 600, 550, 650, 600, "last cell in image space");

    // Identity mapping when the frame matches the client size.
    checkRect(imageToClient(cellRectImage(det, 2, 3), 1100, 1100, 1100, 1100),
              250, 150, 300, 200, "image->client identity mapping");

    // Half-size client (frame captured at 200% of the client size).
    checkRect(imageToClient(cellRectImage(det, 2, 3), 1100, 1100, 550, 550),
              125, 75, 150, 100, "image->client 0.5x mapping");
    checkRect(boardRectClient(det, 1100, 1100, 550, 550),
              50, 25, 325, 300, "board rect at 0.5x client");

    // 150% DPI: client is 1.5x the captured frame.
    checkRect(cellRectClient(det, 2, 3, 1100, 1100, 1650, 1650),
              375, 225, 450, 300, "cell rect at 1.5x DPI client");

    // Non-uniform scale (frame and client aspect ratios differ).
    checkRect(imageToClient(RectD{100, 100, 200, 200}, 1000, 500, 500, 500),
              50, 100, 100, 200, "image->client non-uniform mapping");

    // Screen mapping adds the client origin and scales to the client size.
    RectD clientScreen{1000, 200, 2100, 1300}; // 1100x1100 client at (1000,200)
    checkRect(cellRectScreen(det, 2, 3, 1100, 1100, clientScreen),
              1250, 350, 1300, 400, "cell rect in screen space");
    checkRect(imageToScreen(boardRectImage(det), 1100, 1100, clientScreen),
              1100, 250, 1650, 800, "board rect in screen space");
    // Same window at 150% DPI: client 1650x1650 on screen.
    RectD clientScreen150{300, 100, 1950, 1750};
    checkRect(cellRectScreen(det, 2, 3, 1100, 1100, clientScreen150),
              675, 325, 750, 400, "cell rect in screen space at 150% DPI");

    // Board signature: stable for identical positions, sensitive to
    // board and rack changes, empty when there is no board.
    Detection same = sampleDetection();
    check(boardSignature(det) == boardSignature(same), "signature stable for same board");
    Detection otherRack = sampleDetection();
    otherRack.rack = "ABCDEFG";
    check(boardSignature(det) != boardSignature(otherRack), "signature changes with rack");
    Detection otherBoard = sampleDetection();
    otherBoard.board[0][0] = 'Q';
    check(boardSignature(det) != boardSignature(otherBoard), "signature changes with board");
    Detection noBoard;
    check(boardSignature(noBoard).empty(), "signature empty without a board");

    // Settle tracking.
    {
        SettleTracker t;
        check(!t.observe(""), "tracker: no board, no solve");
        check(!t.observe("A"), "tracker: first sighting is not settled");
        check(t.observe("A"), "tracker: second identical frame settles");
        check(t.pendingSignature() == "A", "tracker: pending signature is A");
        check(!t.observe("A"), "tracker: pending board is not re-triggered");
        t.markHandled();
        check(!t.observe("A"), "tracker: handled board is not re-solved");
        check(!t.observe(""), "tracker: board lost");
        check(!t.observe("A"), "tracker: same board returning is first sighting again");
        check(!t.observe("A"), "tracker: handled board stays handled after reappearing");
        check(!t.observe("B"), "tracker: new board first sighting");
        check(t.observe("B"), "tracker: new board settles");
        t.markHandled();
        // Board changes again while a third position appears.
        check(!t.observe("C"), "tracker: third board first sighting");
        check(t.observe("C"), "tracker: third board settles");
        check(t.pendingSignature() == "C", "tracker: pending signature is C");
        t.reset();
        check(!t.observe("C"), "tracker: reset clears handled state (first sighting)");
        check(t.observe("C"), "tracker: after reset the board settles again");
    }

    // Captured-frame conversion: DIB pixels are bytes [B,G,R,A], so a
    // little-endian uint32 holds blue in the low byte and red at >>16.
    {
        // One pixel with distinct channels: B=0x10, G=0x20, R=0x30.
        uint32_t px = 0xFF302010u;
        Image img = imageFromBgra(&px, 1, 1);
        check(img.width == 1 && img.height == 1 && img.rgb.size() == 3,
              "bgra: 1x1 frame shape");
        check(img.rgb[0] == 0x30 && img.rgb[1] == 0x20 && img.rgb[2] == 0x10,
              "bgra: channels land in R,G,B order");
        // A cream rack-tile face (as measured on a real PlayScrabble
        // frame): R=250, G=207, B=137. The rack search needs R-B > 30;
        // with red/blue swapped this pixel reads -113 and the tile is
        // invisible — the beta.5 live failure.
        uint32_t tile = 0xFF000000u | (250u << 16) | (207u << 8) | 137u;
        Image timg = imageFromBgra(&tile, 1, 1);
        check((int)timg.rgb[0] - (int)timg.rgb[2] == 113,
              "bgra: warm tile pixel keeps R-B = +113");
        check(imageFromBgra(nullptr, 4, 4).rgb.empty(), "bgra: null pixels give an empty image");
        check(imageFromBgra(&px, 0, 4).rgb.empty(), "bgra: zero width gives an empty image");
    }

    // Full capture path over the synthetic fixtures, when given a
    // fixtures directory (CI does; a bare local run may omit it).
    if (argc > 1) {
        std::filesystem::path dir = argv[1];
        std::vector<std::filesystem::path> jsons;
        for (const auto& e : std::filesystem::directory_iterator(dir))
            if (e.path().extension() == ".json") jsons.push_back(e.path());
        std::sort(jsons.begin(), jsons.end());
        check(!jsons.empty(), "capture path: fixtures found");
        for (const auto& j : jsons) runCapturePathFixture(j);
    }

    std::cout << (g_failures == 0 ? "ALL PASS" : "FAILURES") << ": " << g_passes
              << " passed, " << g_failures << " failed\n";
    return g_failures == 0 ? 0 : 1;
}
