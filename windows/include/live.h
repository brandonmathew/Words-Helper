#pragma once
#include "detect.h"
#include <string>

namespace wordshelper {

// ---- Live-mode geometry (Stage 3) ----
//
// The capture/overlay path works in three coordinate spaces:
//   * image space: pixels of a captured frame; the detector reports the
//     board rectangle and cell pitch here.
//   * client space: pixels of the target window's client area, origin at
//     its top-left; the overlay window covers exactly this area, so it
//     draws in client space.
//   * screen space: physical screen pixels; used to position the overlay
//     window over the target's client area.
// A captured frame usually matches the client size, but DPI scaling or a
// capture-API quirk can make them differ, so every mapping takes both
// sizes explicitly instead of assuming they are equal.

struct RectD {
    double x0 = 0, y0 = 0, x1 = 0, y1 = 0;
    double width() const { return x1 - x0; }
    double height() const { return y1 - y0; }
};

// Board rectangle in image space, from a detection's outer edges.
RectD boardRectImage(const Detection& det);

// One cell's rectangle in image space.
RectD cellRectImage(const Detection& det, int row, int col);

// Maps a rect from image space to client space (origin at the client
// area's top-left). imgW/imgH are the captured frame's size;
// clientW/clientH the client area's size in pixels.
RectD imageToClient(const RectD& r, int imgW, int imgH, int clientW, int clientH);

// Maps a rect from image space to screen space. clientScreen is the
// target client area's rectangle in screen coordinates (its width and
// height are the client size).
RectD imageToScreen(const RectD& r, int imgW, int imgH, const RectD& clientScreen);

// Convenience compositions used by the overlay.
RectD boardRectClient(const Detection& det, int imgW, int imgH, int clientW, int clientH);
RectD cellRectClient(const Detection& det, int row, int col, int imgW, int imgH,
                     int clientW, int clientH);
RectD cellRectScreen(const Detection& det, int row, int col, int imgW, int imgH,
                     const RectD& clientScreen);

// ---- Captured-frame conversion ----
//
// Builds an Image from captured 32-bit pixels. A captured DIB pixel is
// stored as bytes [B, G, R, A]; read as a little-endian uint32, blue is
// the low byte, green is at >>8, and red is at >>16. The channel order
// matters beyond cosmetics: the detector's colour tests key on it (the
// rack search requires red minus blue > 30 for warm tile faces), so a
// red/blue swap makes every rack tile invisible while leaving the
// shape-based board reading intact. Kept here, out of the Win32 capture
// code, so the unit tests pin the byte order exactly.
Image imageFromBgra(const uint32_t* px, int w, int h);

// Builds an Image from a sub-rectangle of a captured frame: the region
// (x0, y0, w, h) of a srcW x srcH source. Same channel order as
// imageFromBgra. The live capture renders the target window at full
// window size (PrintWindow draws the whole window, frame included) and
// uses this to crop the client area out of the rendering, so the
// resulting Image is in client coordinates — the space the overlay
// maps onto the window's client area. Returns an empty Image when the
// region does not fit inside the source.
Image imageFromBgraRegion(const uint32_t* px, int srcW, int srcH, int x0, int y0,
                          int w, int h);

// Offset of the client area's top-left corner within the window's full
// rendering: the client origin in screen coordinates minus the window
// rectangle's origin, both in physical pixels. For a normal window
// this is (frame width, frame + title height); for a maximized window
// it is the frame overhang on each axis (typically 8, 8). PrintWindow's
// rendering is anchored at the window's top-left corner, so captured
// content sits this far from its client coordinates until the client
// region is cropped out — leaving it in shifts the overlay by exactly
// this offset (the beta.6 "slightly off" overlay: +8, +8 on a
// maximized browser window).
struct IntPoint {
    int x = 0, y = 0;
};
IntPoint clientOffsetInWindow(int winLeft, int winTop, int clientScreenX,
                              int clientScreenY);

// ---- Board change / settle tracking ----
//
// A string identifying the playable state of a detection: board size,
// board letters, and rack letters. Two frames with the same signature
// are the same position for solving purposes. Returns "" when the
// detection has no board.
std::string boardSignature(const Detection& det);

// Decides when the live loop should solve. A board is solved once it
// has been seen unchanged in kSettleFrames consecutive frames and it
// differs from the last board already handled (solved or attempted).
// While a board is animating (tiles still being placed), its signature
// keeps changing and no solve is triggered.
class SettleTracker {
public:
    static constexpr int kSettleFrames = 2;

    // Feed one frame's signature ("" = no board in this frame).
    // Returns true when a solve should start for the current signature.
    bool observe(const std::string& signature);

    // Records that the current signature has been solved (or attempted,
    // e.g. no legal move), so it is not solved again until it changes.
    void markHandled();

    // The signature a solve should run for (valid after observe()
    // returned true).
    const std::string& pendingSignature() const { return pending_; }

    void reset();

private:
    std::string seen_;    // signature of the latest frame
    int stableCount_ = 0; // consecutive frames with signature == seen_
    std::string handled_; // last signature solved/attempted
    std::string pending_; // signature observe() last approved for solving
};

} // namespace wordshelper
