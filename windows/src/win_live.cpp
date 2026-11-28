// Live window capture + click-through overlay (Stage 3, Windows only).
//
// Capture: PrintWindow with PW_RENDERFULLCONTENT renders the target
// window's own surface, so browser windows (hardware-accelerated) come
// through even when another window covers them. PrintWindow draws the
// WHOLE window — frame included — anchored at the bitmap's top-left
// corner, so the capture renders at full window size and then crops
// the client area out (see clientOffsetInWindow); feeding the raw
// rendering to the detector would leave the frame in as an offset and
// shift the overlay by that much (measured +8, +8 px on a maximized
// browser window, beta.6). A screen BitBlt of the client area is the
// fallback when PrintWindow fails or returns a blank frame; it copies
// screen pixels at the client origin, so it is already client-aligned.
//
// Overlay: a layered popup using a colour key for transparency. It is
// always on top, click-through (WS_EX_TRANSPARENT), and no-activate, so
// it can never take focus from or block input to the game. It only ever
// draws; there is no input path back into the game.
#ifdef _WIN32

#define NOMINMAX
#include <windows.h>

#include "win_live.h"

#include <algorithm>

namespace wordshelper {

namespace {

#ifndef PW_RENDERFULLCONTENT
#define PW_RENDERFULLCONTENT 0x00000002
#endif

std::wstring processNameFor(HWND hwnd) {
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == 0) return L"";
    HANDLE proc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!proc) return L"";
    wchar_t path[MAX_PATH];
    DWORD len = MAX_PATH;
    std::wstring name;
    if (QueryFullProcessImageNameW(proc, 0, path, &len)) {
        std::wstring full(path, len);
        size_t slash = full.find_last_of(L"\\/");
        name = (slash == std::wstring::npos) ? full : full.substr(slash + 1);
    }
    CloseHandle(proc);
    return name;
}

BOOL CALLBACK enumProc(HWND hwnd, LPARAM param) {
    auto* out = reinterpret_cast<std::vector<WindowChoice>*>(param);
    if (!IsWindowVisible(hwnd)) return TRUE;
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == GetCurrentProcessId()) return TRUE;
    int len = GetWindowTextLengthW(hwnd);
    if (len <= 0) return TRUE;
    // Skip cloaked windows (other virtual desktops, suspended UWP).
    DWORD cloaked = 0;
    // DwmGetWindowAttribute is best-effort; absence is fine.
    static const DWORD DWMWA_CLOAKED_ID = 14;
    HMODULE dwm = GetModuleHandleW(L"dwmapi.dll");
    if (dwm) {
        using DwmFn = HRESULT(WINAPI*)(HWND, DWORD, PVOID, DWORD);
        auto fn = reinterpret_cast<DwmFn>(GetProcAddress(dwm, "DwmGetWindowAttribute"));
        if (fn && SUCCEEDED(fn(hwnd, DWMWA_CLOAKED_ID, &cloaked, sizeof(cloaked))) && cloaked)
            return TRUE;
    }
    WindowChoice choice;
    choice.hwnd = hwnd;
    std::wstring title(static_cast<size_t>(len) + 1, L'\0');
    GetWindowTextW(hwnd, title.data(), len + 1);
    title.resize(static_cast<size_t>(len));
    choice.title = title;
    choice.processName = processNameFor(hwnd);
    choice.minimized = IsIconic(hwnd) != FALSE;
    out->push_back(choice);
    return TRUE;
}

// True when (nearly) every sampled pixel is identical — the signature
// of a failed render rather than a real frame.
bool looksBlank(const uint32_t* px, int w, int h) {
    if (w <= 0 || h <= 0) return true;
    uint32_t first = px[0];
    int samples = 0, same = 0;
    for (int y = 0; y < h; y += std::max(1, h / 16)) {
        for (int x = 0; x < w; x += std::max(1, w / 16)) {
            ++samples;
            if (px[static_cast<size_t>(y) * w + x] == first) ++same;
        }
    }
    return samples > 0 && same == samples;
}

} // namespace

std::vector<WindowChoice> listPickableWindows() {
    std::vector<WindowChoice> out;
    EnumWindows(enumProc, reinterpret_cast<LPARAM>(&out));
    return out;
}

bool targetClientRectScreen(HWND hwnd, RectD& out) {
    if (!IsWindow(hwnd) || IsIconic(hwnd)) return false;
    RECT cr{};
    if (!GetClientRect(hwnd, &cr)) return false;
    int w = cr.right - cr.left, h = cr.bottom - cr.top;
    if (w <= 0 || h <= 0) return false;
    POINT origin{0, 0};
    if (!ClientToScreen(hwnd, &origin)) return false;
    out = RectD{static_cast<double>(origin.x), static_cast<double>(origin.y),
                static_cast<double>(origin.x + w), static_cast<double>(origin.y + h)};
    return true;
}

namespace {

// Creates a top-down 32bpp DIB section of the given size. On success
// returns the bitmap (the caller's DC and SelectObject bookkeeping
// stay with the caller); on failure cleans up and returns nullptr.
HBITMAP makeCaptureBitmap(HDC winDC, int w, int h, void** bits) {
    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; // top-down
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;
    HBITMAP bmp = CreateDIBSection(winDC, &bmi, DIB_RGB_COLORS, bits, nullptr, 0);
    if (!bmp || !*bits) {
        if (bmp) DeleteObject(bmp);
        return nullptr;
    }
    return bmp;
}

} // namespace

bool captureWindowClient(HWND hwnd, Image& out, std::string& error) {
    if (!IsWindow(hwnd)) { error = "the picked window has closed"; return false; }
    if (IsIconic(hwnd)) { error = "the picked window is minimized"; return false; }
    RECT cr{};
    if (!GetClientRect(hwnd, &cr)) { error = "could not read the window's size"; return false; }
    int w = cr.right - cr.left, h = cr.bottom - cr.top;
    if (w <= 0 || h <= 0) { error = "the picked window has no visible area"; return false; }

    HDC winDC = GetDC(hwnd);
    if (!winDC) { error = "could not get a device context for the window"; return false; }

    // Primary path: PrintWindow renders the whole window (frame
    // included) anchored at the bitmap's origin, so render at full
    // window size and crop the client region out of the rendering.
    // The crop offset is measured per window (window rect vs client
    // origin on screen), never assumed.
    RECT wr{};
    if (GetWindowRect(hwnd, &wr)) {
        int ww = wr.right - wr.left, wh = wr.bottom - wr.top;
        POINT origin{0, 0};
        if (ww > 0 && wh > 0 && ClientToScreen(hwnd, &origin)) {
            IntPoint off = clientOffsetInWindow(wr.left, wr.top, origin.x, origin.y);
            HDC memDC = CreateCompatibleDC(winDC);
            void* bits = nullptr;
            HBITMAP bmp = makeCaptureBitmap(winDC, ww, wh, &bits);
            if (bmp) {
                HGDIOBJ old = SelectObject(memDC, bmp);
                bool ok = PrintWindow(hwnd, memDC, PW_RENDERFULLCONTENT) != FALSE;
                const uint32_t* px = static_cast<const uint32_t*>(bits);
                Image cropped;
                if (ok && !looksBlank(px, ww, wh))
                    cropped = imageFromBgraRegion(px, ww, wh, off.x, off.y, w, h);
                SelectObject(memDC, old);
                DeleteObject(bmp);
                if (cropped.width == w && cropped.height == h) {
                    DeleteDC(memDC);
                    ReleaseDC(hwnd, winDC);
                    out = std::move(cropped);
                    return true;
                }
            }
            DeleteDC(memDC);
        }
    }

    // Fallback: copy what is actually on screen over the client area
    // (includes any window covering it — last resort only). The copy
    // starts at the client area's screen origin, so the bitmap is
    // already in client coordinates.
    HDC memDC = CreateCompatibleDC(winDC);
    void* bits = nullptr;
    HBITMAP bmp = makeCaptureBitmap(winDC, w, h, &bits);
    if (!bmp) {
        DeleteDC(memDC);
        ReleaseDC(hwnd, winDC);
        error = "could not allocate the capture bitmap";
        return false;
    }
    HGDIOBJ old = SelectObject(memDC, bmp);
    POINT origin{0, 0};
    ClientToScreen(hwnd, &origin);
    HDC screen = GetDC(nullptr);
    bool ok = BitBlt(memDC, 0, 0, w, h, screen, origin.x, origin.y, SRCCOPY) != FALSE;
    ReleaseDC(nullptr, screen);
    const uint32_t* px = static_cast<const uint32_t*>(bits);
    Image img;
    if (ok) img = imageFromBgra(px, w, h);
    SelectObject(memDC, old);
    DeleteObject(bmp);
    DeleteDC(memDC);
    ReleaseDC(hwnd, winDC);
    if (!ok) {
        error = "capturing the window failed";
        return false;
    }
    out = std::move(img);
    return true;
}

// ---- MoveOverlay ----

namespace {

constexpr COLORREF kKeyColor = RGB(255, 0, 255); // colour-keyed out
MoveOverlay* g_overlayInstance = nullptr;

LRESULT CALLBACK overlayProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == WM_PAINT) {
        PAINTSTRUCT ps;
        HDC hdc = BeginPaint(hwnd, &ps);
        if (g_overlayInstance) g_overlayInstance->paint(hdc);
        EndPaint(hwnd, &ps);
        return 0;
    }
    if (msg == WM_ERASEBKGND) return 1;
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

RECT toRect(const RectD& r) {
    return RECT{static_cast<LONG>(r.x0 + 0.5), static_cast<LONG>(r.y0 + 0.5),
                static_cast<LONG>(r.x1 + 0.5), static_cast<LONG>(r.y1 + 0.5)};
}

} // namespace

bool MoveOverlay::create(HINSTANCE instance) {
    if (hwnd_) return true;
    static bool classRegistered = false;
    if (!classRegistered) {
        WNDCLASSW wc{};
        wc.lpfnWndProc = overlayProc;
        wc.hInstance = instance;
        wc.lpszClassName = L"WordsHelperMoveOverlay";
        if (!RegisterClassW(&wc)) return false;
        classRegistered = true;
    }
    hwnd_ = CreateWindowExW(
        WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_NOACTIVATE |
            WS_EX_TOOLWINDOW,
        L"WordsHelperMoveOverlay", nullptr, WS_POPUP, 0, 0, 10, 10, nullptr, nullptr,
        instance, nullptr);
    if (!hwnd_) return false;
    SetLayeredWindowAttributes(hwnd_, kKeyColor, 235, LWA_COLORKEY | LWA_ALPHA);
    font_ = CreateFontW(-17, 0, 0, 0, FW_BOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
                        OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, DEFAULT_QUALITY,
                        DEFAULT_PITCH | FF_SWISS, L"Segoe UI");
    g_overlayInstance = this;
    return true;
}

void MoveOverlay::destroy() {
    if (hwnd_) {
        DestroyWindow(hwnd_);
        hwnd_ = nullptr;
    }
    if (font_) {
        DeleteObject(font_);
        font_ = nullptr;
    }
    if (g_overlayInstance == this) g_overlayInstance = nullptr;
    hasMove_ = false;
}

void MoveOverlay::showMove(const RectD& clientScreen, const Detection& det, int imgW,
                           int imgH, int clientW, int clientH, const Move& move) {
    if (!hwnd_) return;
    det_ = det;
    imgW_ = imgW;
    imgH_ = imgH;
    move_ = move;
    hasMove_ = true;
    std::string label = move.word + " - " + std::to_string(move.score) + " pts";
    label_ = std::wstring(label.begin(), label.end());
    SetWindowPos(hwnd_, HWND_TOPMOST, static_cast<int>(clientScreen.x0 + 0.5),
                 static_cast<int>(clientScreen.y0 + 0.5), std::max(1, clientW),
                 std::max(1, clientH), SWP_NOACTIVATE | SWP_SHOWWINDOW);
    InvalidateRect(hwnd_, nullptr, TRUE);
}

void MoveOverlay::trackTo(const RectD& clientScreen, int clientW, int clientH) {
    if (!hwnd_ || !IsWindowVisible(hwnd_)) return;
    SetWindowPos(hwnd_, HWND_TOPMOST, static_cast<int>(clientScreen.x0 + 0.5),
                 static_cast<int>(clientScreen.y0 + 0.5), std::max(1, clientW),
                 std::max(1, clientH), SWP_NOACTIVATE);
    InvalidateRect(hwnd_, nullptr, TRUE);
}

void MoveOverlay::hide() {
    if (hwnd_) ShowWindow(hwnd_, SW_HIDE);
}

bool MoveOverlay::visible() const { return hwnd_ && IsWindowVisible(hwnd_); }

void MoveOverlay::paint(HDC hdc) {
    RECT rc{};
    GetClientRect(hwnd_, &rc);
    HBRUSH bg = CreateSolidBrush(kKeyColor);
    FillRect(hdc, &rc, bg);
    DeleteObject(bg);
    if (!hasMove_) return;
    int clientW = rc.right - rc.left, clientH = rc.bottom - rc.top;
    if (clientW <= 0 || clientH <= 0 || imgW_ <= 0 || imgH_ <= 0) return;

    // Board outline.
    RECT board = toRect(boardRectClient(det_, imgW_, imgH_, clientW, clientH));
    HPEN boardPen = CreatePen(PS_SOLID, 3, RGB(255, 200, 0));
    HGDIOBJ oldPen = SelectObject(hdc, boardPen);
    HGDIOBJ oldBrush = SelectObject(hdc, GetStockObject(HOLLOW_BRUSH));
    Rectangle(hdc, board.left, board.top, board.right, board.bottom);
    SelectObject(hdc, oldBrush);
    SelectObject(hdc, oldPen);
    DeleteObject(boardPen);

    // Move cells: translucent-look green fill (dithered solid under the
    // window's constant alpha) plus a solid outline.
    HBRUSH cellBrush = CreateSolidBrush(RGB(0, 210, 0));
    HPEN cellPen = CreatePen(PS_SOLID, 2, RGB(0, 120, 0));
    int len = static_cast<int>(move_.word.size());
    for (int i = 0; i < len; ++i) {
        int r = move_.startRow + (move_.direction == "down" ? i : 0);
        int c = move_.startCol + (move_.direction == "across" ? i : 0);
        RECT cell = toRect(cellRectClient(det_, r, c, imgW_, imgH_, clientW, clientH));
        FillRect(hdc, &cell, cellBrush);
        oldPen = SelectObject(hdc, cellPen);
        oldBrush = SelectObject(hdc, GetStockObject(HOLLOW_BRUSH));
        Rectangle(hdc, cell.left, cell.top, cell.right, cell.bottom);
        SelectObject(hdc, oldBrush);
        SelectObject(hdc, oldPen);
    }
    DeleteObject(cellBrush);
    DeleteObject(cellPen);

    // Label: dark green plate with white bold text, above the board
    // when there is room, otherwise just inside its top edge.
    if (!label_.empty() && font_) {
        HGDIOBJ oldFont = SelectObject(hdc, font_);
        SIZE extent{};
        GetTextExtentPoint32W(hdc, label_.c_str(), static_cast<int>(label_.size()),
                              &extent);
        const int padX = 8, padY = 4;
        int lw = extent.cx + 2 * padX, lh = extent.cy + 2 * padY;
        int lx = board.left;
        int ly = board.top - lh - 4;
        if (ly < 0) ly = board.top + 4;
        if (lx + lw > clientW) lx = std::max(0, clientW - lw);
        RECT plate{lx, ly, lx + lw, ly + lh};
        HBRUSH plateBrush = CreateSolidBrush(RGB(16, 92, 16));
        FillRect(hdc, &plate, plateBrush);
        DeleteObject(plateBrush);
        SetBkMode(hdc, TRANSPARENT);
        SetTextColor(hdc, RGB(255, 255, 255));
        RECT textRect{lx + padX, ly + padY, lx + lw - padX, ly + lh - padY};
        DrawTextW(hdc, label_.c_str(), -1, &textRect, DT_LEFT | DT_VCENTER);
        SelectObject(hdc, oldFont);
    }
}

} // namespace wordshelper

#endif // _WIN32
