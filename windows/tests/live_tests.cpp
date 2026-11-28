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

bool nearTol(double a, double b, double tol) { return std::fabs(a - b) <= tol; }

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

// The framed capture path: PrintWindow renders the whole window, frame
// included, so the live capture embeds the client image in a larger
// window-sized rendering and crops the client region out (the beta.6
// overlay offset bug: without the crop the frame stays in as a
// translation and the overlay lands that far off the board). Simulate
// exactly that: pack the fixture into DIB form, embed it at the
// measured maximized-window offset (8, 8) inside a larger buffer with
// frame pixels around it, crop with imageFromBgraRegion at the offset
// clientOffsetInWindow reports, and require the cropped image to be
// byte-identical to the fixture and the detection to match the direct
// capture path exactly — same board rect included.
void runFramedCapturePathFixture(const std::filesystem::path& jsonPath) {
    std::string err;
    JsonValue truth = parseJson(readFile(jsonPath), &err);
    std::string id = truth.find("id")->asString();
    std::filesystem::path imgPath = jsonPath;
    imgPath.replace_extension(".png");
    Image img;
    check(loadImage(imgPath.string(), img), id + " (framed capture): image loads");
    if (img.width <= 0) return;

    // Direct path (client-sized rendering) for the reference detection.
    std::vector<uint32_t> dib(static_cast<size_t>(img.width) * img.height);
    for (size_t i = 0; i < dib.size(); ++i) {
        uint32_t r = img.rgb[3 * i], g = img.rgb[3 * i + 1], b = img.rgb[3 * i + 2];
        dib[i] = 0xFF000000u | (r << 16) | (g << 8) | b;
    }
    Detection direct = detectBoard(imageFromBgra(dib.data(), img.width, img.height));
    check(direct.ok, id + " (framed capture): direct detection ok");
    if (!direct.ok) return;

    // Window-sized rendering: the client image sits at the client
    // area's offset within the window. A maximized window's rect
    // starts at (-8, -8) with the client origin at screen (0, 0).
    IntPoint off = clientOffsetInWindow(-8, -8, 0, 0);
    check(off.x == 8 && off.y == 8, id + " (framed capture): maximized offset is (8, 8)");
    int ww = img.width + 2 * off.x, wh = img.height + 2 * off.y;
    std::vector<uint32_t> win(static_cast<size_t>(ww) * wh, 0xFF3A3F4Au);
    for (int y = 0; y < img.height; ++y)
        for (int x = 0; x < img.width; ++x)
            win[static_cast<size_t>(off.y + y) * ww + (off.x + x)] =
                dib[static_cast<size_t>(y) * img.width + x];

    Image cropped = imageFromBgraRegion(win.data(), ww, wh, off.x, off.y,
                                        img.width, img.height);
    check(cropped.width == img.width && cropped.height == img.height,
          id + " (framed capture): cropped size is the client size");
    check(cropped.rgb == img.rgb,
          id + " (framed capture): cropped pixels are byte-identical to the client image");
    Detection d = detectBoard(cropped);
    check(d.ok, id + " (framed capture): board located");
    if (!d.ok) return;
    check(d.left == direct.left && d.top == direct.top && d.right == direct.right &&
              d.bottom == direct.bottom,
          id + " (framed capture): board rect matches the direct path exactly");
    check(d.board == direct.board, id + " (framed capture): board letters match");
    check(d.rack == truth.find("rack")->asString(), id + " (framed capture): rack letters");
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

    // Region conversion: the capture crops the client area out of a
    // full-window rendering. Pixel values encode their coordinates so
    // any offset or stride mistake shows up as wrong values.
    {
        // 4x3 source; pixel (x, y) = R:10x+y, G:50+5y, B:90+x (BGRA pack).
        std::vector<uint32_t> src(12);
        for (int y = 0; y < 3; ++y)
            for (int x = 0; x < 4; ++x)
                src[y * 4 + x] = 0xFF000000u | ((uint32_t)(10 * x + y) << 16) |
                                 ((uint32_t)(50 + 5 * y) << 8) | (uint32_t)(90 + x);
        Image whole = imageFromBgra(src.data(), 4, 3);
        Image region = imageFromBgraRegion(src.data(), 4, 3, 1, 1, 2, 2);
        check(region.width == 2 && region.height == 2 && region.rgb.size() == 12,
              "bgra region: shape");
        // Region pixel (0, 0) is source pixel (1, 1): R=11, G=55, B=91.
        check(region.rgb[0] == 11 && region.rgb[1] == 55 && region.rgb[2] == 91,
              "bgra region: first pixel comes from the region origin");
        // Region pixel (1, 1) is source pixel (2, 2): R=22, G=60, B=92.
        check(region.rgb[9] == 22 && region.rgb[10] == 60 && region.rgb[11] == 92,
              "bgra region: last pixel respects the source stride");
        Image all = imageFromBgraRegion(src.data(), 4, 3, 0, 0, 4, 3);
        check(all.rgb == whole.rgb, "bgra region: full-frame region matches imageFromBgra");
        check(imageFromBgraRegion(src.data(), 4, 3, 3, 0, 2, 2).rgb.empty(),
              "bgra region: region past the right edge is empty");
        check(imageFromBgraRegion(src.data(), 4, 3, 0, 2, 2, 2).rgb.empty(),
              "bgra region: region past the bottom edge is empty");
        check(imageFromBgraRegion(src.data(), 4, 3, -1, 0, 2, 2).rgb.empty(),
              "bgra region: negative origin is empty");
    }

    // Client offset within the window rendering: measured from the
    // window rect and the client origin in screen coordinates.
    check(clientOffsetInWindow(-8, -8, 0, 0).x == 8 &&
              clientOffsetInWindow(-8, -8, 0, 0).y == 8,
          "client offset: maximized window is the frame overhang (8, 8)");
    check(clientOffsetInWindow(100, 50, 108, 81).x == 8 &&
              clientOffsetInWindow(100, 50, 108, 81).y == 31,
          "client offset: restored window includes the title bar");
    check(clientOffsetInWindow(0, 0, 0, 0).x == 0 &&
              clientOffsetInWindow(0, 0, 0, 0).y == 0,
          "client offset: frameless window is zero");

    // The measured beta.6 case (Brandon's live PlayScrabble frame,
    // maximized Edge, 1920x1080; see the overlay-alignment issue).
    // Ground truth from the clean screenshot of the same game plus the
    // DAUNT tiles' bounding boxes: board rect [258, 158]-[881, 780],
    // pitch 41.533 x 41.467. The detection the app made on the shifted
    // capture read [266, 166]-[889, 789] with pitch 41.533 x 41.533 —
    // the whole board translated by the frame offset. After the
    // capture crops the client region out, the detection is translated
    // back by the offset, and the overlay's cell rects (image->client
    // is the identity when frame and client sizes match) must land on
    // the true cells: QUOTE occupies column 10, rows 4..8.
    {
        IntPoint off = clientOffsetInWindow(-8, -8, 0, 0);
        Detection shifted;
        shifted.ok = true;
        shifted.left = 266; shifted.top = 166; shifted.right = 889; shifted.bottom = 789;
        shifted.pitchX = (889.0 - 266) / 15; shifted.pitchY = (789.0 - 166) / 15;
        shifted.size = 15;
        Detection fixed = shifted;
        fixed.left -= off.x; fixed.top -= off.y;
        fixed.right -= off.x; fixed.bottom -= off.y;

        const double truthLeft = 258, truthTop = 158, truthRight = 881, truthBottom = 780;
        const double truthPitchX = (truthRight - truthLeft) / 15;
        const double truthPitchY = (truthBottom - truthTop) / 15;
        check(nearTol(fixed.left, truthLeft, 1.5) && nearTol(fixed.top, truthTop, 1.5) &&
                  nearTol(fixed.right, truthRight, 1.5) &&
                  nearTol(fixed.bottom, truthBottom, 1.5),
              "measured case: corrected board rect lands on the true rect within 1.5 px");
        bool centresOk = true, bugVisible = true;
        for (int r = 4; r <= 8; ++r) {
            RectD cellFixed = cellRectImage(fixed, r, 10);
            RectD cellBuggy = cellRectImage(shifted, r, 10);
            double tcx = truthLeft + 10.5 * truthPitchX;
            double tcy = truthTop + (r + 0.5) * truthPitchY;
            double fcx = (cellFixed.x0 + cellFixed.x1) / 2;
            double fcy = (cellFixed.y0 + cellFixed.y1) / 2;
            double bcx = (cellBuggy.x0 + cellBuggy.x1) / 2;
            double bcy = (cellBuggy.y0 + cellBuggy.y1) / 2;
            if (!nearTol(fcx, tcx, 1.5) || !nearTol(fcy, tcy, 1.5)) centresOk = false;
            if (std::fabs(bcx - tcx) < 5 || std::fabs(bcy - tcy) < 5) bugVisible = false;
        }
        check(centresOk,
              "measured case: QUOTE cell centres land within 1.5 px of the true centres");
        check(bugVisible,
              "measured case: without the crop the same cells sit >5 px off (the beta.6 bug)");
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
        for (const auto& j : jsons) runFramedCapturePathFixture(j);
    }

    std::cout << (g_failures == 0 ? "ALL PASS" : "FAILURES") << ": " << g_passes
              << " passed, " << g_failures << " failed\n";
    return g_failures == 0 ? 0 : 1;
}
