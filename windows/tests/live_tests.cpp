// Live-mode tests (Stage 3): the coordinate mapping the capture and
// overlay code uses (image space -> client space -> screen space,
// including DPI-style scaling), the board signature, and the
// change/settle tracking that decides when the live loop solves.
//
//   live_tests
#include <cmath>
#include <iostream>
#include <string>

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

} // namespace

int main() {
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

    std::cout << (g_failures == 0 ? "ALL PASS" : "FAILURES") << ": " << g_passes
              << " passed, " << g_failures << " failed\n";
    return g_failures == 0 ? 0 : 1;
}
