#pragma once
#ifdef _WIN32

#include "detect.h"
#include "live.h"
#include "solver.h"
#include <windows.h>
#include <string>
#include <vector>

namespace wordshelper {

// One pickable top-level window for the live-capture picker.
struct WindowChoice {
    HWND hwnd = nullptr;
    std::wstring title;
    std::wstring processName; // exe file name, e.g. "chrome.exe"
    bool minimized = false;
};

// Lists visible top-level windows that have a title, excluding windows
// owned by this process. Minimized windows are included and flagged.
std::vector<WindowChoice> listPickableWindows();

// The window's client area in screen coordinates (physical pixels; the
// app runs per-monitor DPI aware). False when the window is gone,
// minimized, or has a zero-size client area.
bool targetClientRectScreen(HWND hwnd, RectD& out);

// Captures the window's client area into an Image, in client
// coordinates. Uses PrintWindow with PW_RENDERFULLCONTENT, which
// renders browser/GPU windows even while occluded; PrintWindow draws
// the whole window (frame included), so the rendering is made at full
// window size and the client area is cropped out of it — without the
// crop, the frame offset stays in the image and the overlay lands that
// far off the board. When PrintWindow fails or returns a blank frame,
// falls back to copying the client area from the screen (which sees
// whatever is on top). False with `error` set when the window is
// gone/minimized or the capture fails.
bool captureWindowClient(HWND hwnd, Image& out, std::string& error);

// Transparent, always-on-top, click-through overlay that draws the
// solved move over the target window's client area. It is shown with
// SW_SHOWNOACTIVATE and has WS_EX_NOACTIVATE + WS_EX_TRANSPARENT, so it
// never takes focus and never intercepts clicks. Show-only: it draws,
// nothing more.
class MoveOverlay {
public:
    bool create(HINSTANCE instance);
    void destroy();

    // Positions the overlay over the client area (screen coordinates)
    // and draws the move: the board outline, the move's cells
    // highlighted, and a "WORD - NN pts" label. det is the detection
    // from the captured frame the move was solved on; imgW/imgH are
    // that frame's size; clientW/clientH the client area's size.
    void showMove(const RectD& clientScreen, const Detection& det, int imgW, int imgH,
                  int clientW, int clientH, const Move& move);

    // Repositions the overlay over a moved/resized client area, keeping
    // the last drawn move mapped onto the new client size. No-op while
    // hidden.
    void trackTo(const RectD& clientScreen, int clientW, int clientH);

    void hide();
    bool visible() const;

    // Redraws from the stored content (called by the window proc).
    void paint(HDC hdc);

private:
    HWND hwnd_ = nullptr;
    HFONT font_ = nullptr;
    bool hasMove_ = false;
    Detection det_;
    int imgW_ = 0, imgH_ = 0;
    Move move_;
    std::wstring label_;
};

} // namespace wordshelper

#endif // _WIN32
