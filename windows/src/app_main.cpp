// WordsHelper: Win32 front end.
//
// Stage 1: app name/version, persisted update channel with a Stable/Beta
// toggle, and the updater.
//
// Stage 2 app integration: an offline screenshot test flow. Open a
// screenshot (file picker or drag-and-drop) and the app runs the same
// detect -> solve path as the CLI harness (app_flow.cpp): the image is
// shown with the detected board outlined and the best move's cells
// highlighted, and a text panel shows the detected board, rack, and the
// suggested move — or an honest explanation when no board, no readable
// rack, or no legal move is found.
//
// Stage 3: true auto-update (launch check, background download, staged
// restart prompt), live window capture with a window picker, and a
// click-through overlay that draws the best move over the live game.
// The live loop captures the picked window about once a second, solves
// each new board once it settles, and keeps the last solved move on the
// overlay while the next solve runs. Show-only: the overlay never takes
// focus or clicks, and nothing ever sends input to the game.
#ifdef _WIN32

#define NOMINMAX
#include <windows.h>
#include <commdlg.h>
#include <shellapi.h>

#include <atomic>
#include <memory>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "app_flow.h"
#include "live.h"
#include "updater.h"
#include "version.h"
#include "win_live.h"

namespace {

using wordshelper::Channel;
using wordshelper::Analysis;
using wordshelper::AnalysisStatus;
using wordshelper::Detection;
using wordshelper::Image;
using wordshelper::MoveOverlay;
using wordshelper::SettleTracker;
using wordshelper::UpdateInfo;
using wordshelper::WindowChoice;

constexpr int IDC_CHANNEL_TOGGLE = 1001;
constexpr int IDC_START = 1002;
constexpr int IDC_STOP = 1003;
constexpr int IDC_CHECK_UPDATES = 1004;
constexpr int IDC_STATUS = 1005;
constexpr int IDC_CHANNEL_LABEL = 1006;
constexpr int IDC_OPEN = 1007;
constexpr int IDC_IMAGE_VIEW = 1008;
constexpr int IDC_REPORT = 1009;
constexpr int IDC_AUTOUPDATE = 1010;
constexpr int IDC_UPDATE_BANNER = 1011;
constexpr int IDC_UPDATE_RESTART = 1012;
constexpr int IDC_UPDATE_LATER = 1013;
constexpr int IDC_PICK_WINDOW = 1014;
constexpr int IDC_LIVE_LABEL = 1015;

constexpr UINT WM_ANALYSIS_DONE = WM_APP + 1;
constexpr UINT WM_AUTOCHECK_START = WM_APP + 2;
constexpr UINT WM_AUTOUPDATE_STAGED = WM_APP + 3;
constexpr UINT WM_AUTOUPDATE_FAILED = WM_APP + 4;
constexpr UINT WM_LIVE_FRAME = WM_APP + 5;

constexpr UINT_PTR IDT_LIVE_TRACK = 1;
constexpr int kLiveTicksPerCapture = 5; // 200 ms timer -> ~1 s captures

HINSTANCE g_instance = nullptr;
Channel g_channel = Channel::Beta;
bool g_autoUpdate = true;

HWND g_imageView = nullptr;
HWND g_report = nullptr;
HFONT g_reportFont = nullptr;

Image g_image;                 // decoded screenshot (empty until one loads)
HBITMAP g_bitmap = nullptr;    // display copy of g_image
std::string g_fileName;        // display name of the loaded file
std::unique_ptr<Analysis> g_analysis;

wordshelper::DictionarySet g_dictSet;
bool g_dictTried = false;
bool g_dictAnyLoaded = false;

std::thread g_worker;
std::atomic<bool> g_analyzing{false};

// ---- auto-update state ----
bool g_autoChecked = false;       // a launch check has been kicked off
std::atomic<bool> g_autoCheckRunning{false};
std::thread g_updateThread;
bool g_updateStaged = false;      // a verified update zip is on disk
UpdateInfo g_stagedInfo;
std::string g_stagedZip;
bool g_updateDismissed = false;   // user chose "Later" this session

// ---- live state ----
MoveOverlay g_overlay;
SettleTracker g_tracker; // touched only by the live worker (session-guarded)
bool g_liveActive = false;
HWND g_liveTarget = nullptr;
std::wstring g_liveTargetTitle;
std::atomic<unsigned> g_liveSession{0};
std::thread g_liveWorker;
bool g_liveBusy = false;          // a capture/solve iteration is in flight
unsigned g_liveBusySession = 0;
int g_liveTick = 0;
Detection g_liveDet;              // latest live detection (ok flag rules)
int g_liveImgW = 0, g_liveImgH = 0;
bool g_liveHasMove = false;
wordshelper::Move g_liveMove;
std::string g_liveMoveSig;        // board signature g_liveMove was solved for
bool g_liveTargetGone = false;

struct StagedPayload {
    UpdateInfo info;
    std::string zipPath;
};

// One live capture/detect/(maybe) solve result, posted to the UI thread.
struct LiveFrame {
    unsigned session = 0;
    bool captureOk = false;
    std::string captureError;
    bool windowGone = false;
    int imgW = 0, imgH = 0;
    Detection detection;
    bool solved = false;
    std::unique_ptr<Analysis> analysis; // set when solved
};

std::wstring widen(const std::string& s) { return std::wstring(s.begin(), s.end()); }
std::string narrowStr(const std::wstring& ws) {
    if (ws.empty()) return std::string();
    int n = WideCharToMultiByte(CP_UTF8, 0, ws.c_str(), -1, nullptr, 0, nullptr, nullptr);
    std::string out(static_cast<size_t>(n > 0 ? n - 1 : 0), '\0');
    if (n > 1) WideCharToMultiByte(CP_UTF8, 0, ws.c_str(), -1, out.data(), n, nullptr, nullptr);
    return out;
}

// Narrow a wide path for the ANSI file APIs stb_image/fstream use.
std::string narrowPath(const std::wstring& ws) {
    if (ws.empty()) return std::string();
    int n = WideCharToMultiByte(CP_ACP, 0, ws.c_str(), -1, nullptr, 0, nullptr, nullptr);
    std::string out(static_cast<size_t>(n > 0 ? n - 1 : 0), '\0');
    if (n > 1) WideCharToMultiByte(CP_ACP, 0, ws.c_str(), -1, out.data(), n, nullptr, nullptr);
    return out;
}

std::wstring exeDirectory() {
    wchar_t buf[MAX_PATH];
    DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) return L".";
    std::wstring path(buf, n);
    size_t slash = path.find_last_of(L"\\/");
    return slash == std::wstring::npos ? L"." : path.substr(0, slash);
}

void setStatus(HWND hwnd, const std::string& text) {
    SetWindowTextW(GetDlgItem(hwnd, IDC_STATUS), widen(text).c_str());
}

void refreshChannelLabel(HWND hwnd) {
    std::string label = "Update channel: " + wordshelper::channelName(g_channel);
    SetWindowTextW(GetDlgItem(hwnd, IDC_CHANNEL_LABEL), widen(label).c_str());
}

void refreshLiveLabel(HWND hwnd) {
    std::string label = "Live window: ";
    label += g_liveTarget ? narrowStr(g_liveTargetTitle) : "(none picked)";
    SetWindowTextW(GetDlgItem(hwnd, IDC_LIVE_LABEL), widen(label).c_str());
}

void setReport(const std::string& text) {
    // EDIT controls want CRLF line endings.
    std::string crlf;
    crlf.reserve(text.size() + 64);
    for (char ch : text) {
        if (ch == '\n') crlf += "\r\n";
        else crlf += ch;
    }
    SetWindowTextW(g_report, widen(crlf).c_str());
}

// Loads both per-game dictionaries (words-scrabble.txt and
// words-wwf.txt) from next to the executable. Each loads independently:
// if one file is missing the other still works, and the analysis flags
// the substitution when it has to use the other game's list.
void ensureDictionaries() {
    if (g_dictTried) return;
    g_dictTried = true;
    std::wstring dir = exeDirectory();
    auto loadOne = [&](const wchar_t* fileName, std::vector<std::string>& out) {
        const std::wstring candidates[] = {dir + L"\\" + fileName,
                                           dir + L"\\dictionary\\" + fileName,
                                           fileName};
        std::string error;
        for (const std::wstring& cand : candidates) {
            std::vector<std::string> words;
            if (wordshelper::loadDictionaryFile(narrowPath(cand), words, error)) {
                out = std::move(words);
                return;
            }
        }
    };
    loadOne(L"words-scrabble.txt", g_dictSet.scrabble);
    loadOne(L"words-wwf.txt", g_dictSet.wwf);
    g_dictAnyLoaded = !g_dictSet.scrabble.empty() || !g_dictSet.wwf.empty();
}

HBITMAP bitmapFromImage(const Image& img) {
    if (img.width <= 0 || img.height <= 0) return nullptr;
    BITMAPINFO bmi{};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = img.width;
    bmi.bmiHeader.biHeight = -img.height; // top-down
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;
    void* bits = nullptr;
    HDC screen = GetDC(nullptr);
    HBITMAP bmp = CreateDIBSection(screen, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    ReleaseDC(nullptr, screen);
    if (!bmp || !bits) {
        if (bmp) DeleteObject(bmp);
        return nullptr;
    }
    uint32_t* px = static_cast<uint32_t*>(bits);
    for (int i = 0; i < img.width * img.height; ++i) {
        uint32_t r = img.rgb[3 * i], g = img.rgb[3 * i + 1], b = img.rgb[3 * i + 2];
        px[i] = (255u << 24) | (r << 16) | (g << 8) | b;
    }
    return bmp;
}

const char* bonusToken(wordshelper::Bonus b) {
    switch (b) {
        case wordshelper::Bonus::DL: return "DL";
        case wordshelper::Bonus::TL: return "TL";
        case wordshelper::Bonus::DW: return "DW";
        case wordshelper::Bonus::TW: return "TW";
        default: return "--";
    }
}

std::string buildReport() {
    std::ostringstream ss;
    ss << "File: " << g_fileName << "\n\n";
    if (!g_dictAnyLoaded) {
        ss << "NOTE: neither dictionary file (words-scrabble.txt, "
              "words-wwf.txt) was found next to WordsHelper.exe, so no "
              "move can be suggested. Detection results are still "
              "shown.\n\n";
    }
    if (!g_analysis) {
        ss << "Analyzing...\n";
        return ss.str();
    }
    const Analysis& a = *g_analysis;
    if (!a.detection.ok) {
        ss << a.message << "\n\n"
              "Try a screenshot where the whole board is visible.\n";
        return ss.str();
    }
    const Detection& d = a.detection;
    ss << "Board found: " << d.size << " x " << d.size << "\n";
    ss << "Layout matched: "
       << (d.fingerprintUsed ? d.fingerprintName : std::string("none (bonuses read from the image)"))
       << "\n";
    if (d.startRow >= 0)
        ss << "Start cell: row " << (d.startRow + 1) << ", column " << (d.startCol + 1) << "\n";
    ss << "Scoring profile: " << a.profile.name << " (bingo +" << a.profile.bingoBonus << ")\n";
    if (a.profile.assumed)
        ss << "NOTE: no known layout matched, so the game was assumed from the board; "
              "the dictionary follows that assumption.\n";
    if (g_dictAnyLoaded && !a.dictionaryName.empty()) {
        ss << "Dictionary: " << a.dictionaryName << ", " << a.dictionaryWords << " words\n";
        if (a.dictionaryFallback)
            ss << "NOTE: the dictionary file for this game was not found, so the "
                  "other game's list was used.\n";
    }
    ss << "\nBoard (letters):\n";
    for (int r = 0; r < d.size; ++r) {
        ss << "  ";
        for (int c = 0; c < d.size; ++c) {
            if (c) ss << ' ';
            ss << d.board[r][c];
        }
        ss << "\n";
    }
    ss << "\nBonuses:\n";
    for (int r = 0; r < d.size; ++r) {
        ss << "  ";
        for (int c = 0; c < d.size; ++c) {
            if (c) ss << ' ';
            ss << bonusToken(d.bonuses[r][c]);
        }
        ss << "\n";
    }
    ss << "\nRack: ";
    if (d.rackDisplay.empty()) {
        ss << "(no rack tiles found)";
    } else {
        for (size_t i = 0; i < d.rackDisplay.size(); ++i) {
            if (i) ss << ' ';
            ss << d.rackDisplay[i];
        }
    }
    ss << "\n";
    if (a.rackUnreadable > 0) {
        ss << "(" << a.rackUnreadable
           << " rack slot(s) showed no readable letter - empty slot or unreadable tile. "
              "The search used only the letters shown.)\n";
    }
    ss << "\n";
    switch (a.status) {
        case AnalysisStatus::Ok:
            ss << "Best move: " << a.move->word << " - " << a.move->score << " pts, "
               << a.move->direction << ", starting row " << (a.move->startRow + 1) << " column "
               << (a.move->startCol + 1) << ", ending row " << (a.move->endRow + 1) << " column "
               << (a.move->endCol + 1) << ".\n";
            break;
        default:
            ss << a.message << "\n";
            break;
    }
    return ss.str();
}

// ---- image view (child window that paints the screenshot + overlay) ----

struct ViewGeom {
    double scale = 1;
    int dx = 0, dy = 0; // top-left of the drawn image, in view pixels
};

ViewGeom viewGeom(HWND hwnd) {
    RECT rc;
    GetClientRect(hwnd, &rc);
    ViewGeom g;
    double sx = static_cast<double>(rc.right) / g_image.width;
    double sy = static_cast<double>(rc.bottom) / g_image.height;
    g.scale = sx < sy ? sx : sy;
    int dw = static_cast<int>(g_image.width * g.scale);
    int dh = static_cast<int>(g_image.height * g.scale);
    g.dx = (rc.right - dw) / 2;
    g.dy = (rc.bottom - dh) / 2;
    return g;
}

RECT imageRectToView(const ViewGeom& g, double x0, double y0, double x1, double y1) {
    RECT r;
    r.left = g.dx + static_cast<int>(x0 * g.scale);
    r.top = g.dy + static_cast<int>(y0 * g.scale);
    r.right = g.dx + static_cast<int>(x1 * g.scale);
    r.bottom = g.dy + static_cast<int>(y1 * g.scale);
    return r;
}

void outlineRect(HDC hdc, const RECT& r, COLORREF color, int width) {
    HPEN pen = CreatePen(PS_SOLID, width, color);
    HGDIOBJ oldPen = SelectObject(hdc, pen);
    HGDIOBJ oldBrush = SelectObject(hdc, GetStockObject(HOLLOW_BRUSH));
    Rectangle(hdc, r.left, r.top, r.right, r.bottom);
    SelectObject(hdc, oldBrush);
    SelectObject(hdc, oldPen);
    DeleteObject(pen);
}

void fillRectTranslucent(HDC hdc, const RECT& r, COLORREF color) {
    // 1x1 premultiplied-alpha DIB for AlphaBlend.
    static HBITMAP fillBmp = nullptr;
    if (!fillBmp) {
        BITMAPINFO bmi{};
        bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth = 1;
        bmi.bmiHeader.biHeight = -1;
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = BI_RGB;
        void* bits = nullptr;
        fillBmp = CreateDIBSection(nullptr, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    }
    if (!fillBmp) return;
    // Recolour the single pixel (premultiplied by alpha=110).
    BITMAP bm{};
    GetObjectW(fillBmp, sizeof(bm), &bm);
    uint32_t* px = static_cast<uint32_t*>(bm.bmBits);
    const uint32_t alpha = 110;
    uint32_t rr = (GetRValue(color) * alpha) / 255;
    uint32_t gg = (GetGValue(color) * alpha) / 255;
    uint32_t bb = (GetBValue(color) * alpha) / 255;
    *px = (alpha << 24) | (rr << 16) | (gg << 8) | bb;
    HDC mem = CreateCompatibleDC(hdc);
    HGDIOBJ old = SelectObject(mem, fillBmp);
    BLENDFUNCTION bf{};
    bf.BlendOp = AC_SRC_OVER;
    bf.SourceConstantAlpha = 255;
    bf.AlphaFormat = AC_SRC_ALPHA;
    AlphaBlend(hdc, r.left, r.top, r.right - r.left, r.bottom - r.top, mem, 0, 0, 1, 1, bf);
    SelectObject(mem, old);
    DeleteDC(mem);
}

LRESULT CALLBACK imageViewProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == WM_PAINT) {
        PAINTSTRUCT ps;
        HDC hdc = BeginPaint(hwnd, &ps);
        RECT rc;
        GetClientRect(hwnd, &rc);
        HBRUSH bg = CreateSolidBrush(RGB(38, 38, 38));
        FillRect(hdc, &rc, bg);
        DeleteObject(bg);
        if (!g_bitmap) {
            SetBkMode(hdc, TRANSPARENT);
            SetTextColor(hdc, RGB(200, 200, 200));
            const wchar_t* hint = L"Open a screenshot (PNG / JPG / BMP)\nor drag and drop one here.";
            DrawTextW(hdc, hint, -1, &rc, DT_CENTER | DT_VCENTER);
        } else {
            ViewGeom g = viewGeom(hwnd);
            int dw = static_cast<int>(g_image.width * g.scale);
            int dh = static_cast<int>(g_image.height * g.scale);
            HDC mem = CreateCompatibleDC(hdc);
            HGDIOBJ old = SelectObject(mem, g_bitmap);
            SetStretchBltMode(hdc, HALFTONE);
            StretchBlt(hdc, g.dx, g.dy, dw, dh, mem, 0, 0, g_image.width, g_image.height, SRCCOPY);
            SelectObject(mem, old);
            DeleteDC(mem);
            if (g_analysis && g_analysis->detection.ok) {
                const Detection& d = g_analysis->detection;
                RECT board = imageRectToView(g, d.left, d.top, d.right, d.bottom);
                outlineRect(hdc, board, RGB(255, 200, 0), 3);
                if (d.startRow >= 0) {
                    double x0 = d.left + d.startCol * d.pitchX;
                    double y0 = d.top + d.startRow * d.pitchY;
                    RECT cell = imageRectToView(g, x0, y0, x0 + d.pitchX, y0 + d.pitchY);
                    outlineRect(hdc, cell, RGB(0, 200, 255), 2);
                }
                if (g_analysis->move) {
                    const wordshelper::Move& m = *g_analysis->move;
                    int len = static_cast<int>(m.word.size());
                    for (int i = 0; i < len; ++i) {
                        int r = m.startRow + (m.direction == "down" ? i : 0);
                        int c = m.startCol + (m.direction == "across" ? i : 0);
                        double x0 = d.left + c * d.pitchX;
                        double y0 = d.top + r * d.pitchY;
                        RECT cell = imageRectToView(g, x0, y0, x0 + d.pitchX, y0 + d.pitchY);
                        fillRectTranslucent(hdc, cell, RGB(0, 230, 0));
                        outlineRect(hdc, cell, RGB(0, 230, 0), 2);
                    }
                }
            }
        }
        EndPaint(hwnd, &ps);
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

// ---- auto-update ----

void showUpdateBanner(HWND hwnd, bool show) {
    int cmd = show ? SW_SHOW : SW_HIDE;
    ShowWindow(GetDlgItem(hwnd, IDC_UPDATE_BANNER), cmd);
    ShowWindow(GetDlgItem(hwnd, IDC_UPDATE_RESTART), cmd);
    ShowWindow(GetDlgItem(hwnd, IDC_UPDATE_LATER), cmd);
}

// Shows the staged-update prompt when the gating rules allow it; called
// whenever any input to the decision changes (update staged, analysis
// finished, setting toggled).
void tryShowUpdatePrompt(HWND hwnd) {
    bool analysisRunning = g_analyzing || g_liveBusy;
    if (wordshelper::shouldPromptForUpdate(g_autoUpdate, g_updateStaged,
                                           g_updateDismissed, analysisRunning)) {
        std::string text = "Words Helper " + g_stagedInfo.latestVersion +
                           " is ready - restart to update.";
        SetWindowTextW(GetDlgItem(hwnd, IDC_UPDATE_BANNER), widen(text).c_str());
        showUpdateBanner(hwnd, true);
    } else if (!g_updateStaged || g_updateDismissed || !g_autoUpdate) {
        showUpdateBanner(hwnd, false);
    }
}

void startAutoCheck(HWND hwnd) {
    if (g_autoChecked || g_autoCheckRunning) return;
    if (!g_autoUpdate) return;
    g_autoChecked = true;
    if (g_updateThread.joinable()) g_updateThread.detach();
    g_autoCheckRunning = true;
    Channel channel = g_channel;
    HWND target = hwnd;
    g_updateThread = std::thread([target, channel]() {
        struct Done {
            ~Done() { g_autoCheckRunning = false; }
        } done;
        UpdateInfo info = wordshelper::checkForUpdates(channel, WORDS_HELPER_VERSION);
        if (!info.ok) {
            auto* err = new std::string(info.error);
            if (!PostMessageW(target, WM_AUTOUPDATE_FAILED, 0,
                              reinterpret_cast<LPARAM>(err)))
                delete err;
            return;
        }
        if (!info.updateAvailable) return;
        std::string zip, error;
        if (!wordshelper::downloadUpdate(info, zip, error)) {
            auto* err = new std::string(error);
            if (!PostMessageW(target, WM_AUTOUPDATE_FAILED, 0,
                              reinterpret_cast<LPARAM>(err)))
                delete err;
            return;
        }
        auto* payload = new StagedPayload{info, zip};
        if (!PostMessageW(target, WM_AUTOUPDATE_STAGED, 0,
                          reinterpret_cast<LPARAM>(payload)))
            delete payload;
    });
}

// ---- window picker ----

struct PickerState {
    std::vector<WindowChoice> choices;
    HWND list = nullptr;
    HWND chosen = nullptr;
    std::wstring chosenTitle;
    bool done = false;
    bool ok = false;
};
PickerState g_picker;

constexpr int IDC_PICKER_LIST = 2001;
constexpr int IDC_PICKER_REFRESH = 2002;
constexpr int IDC_PICKER_SELECT = 2003;
constexpr int IDC_PICKER_CANCEL = 2004;

void pickerPopulate() {
    g_picker.choices = wordshelper::listPickableWindows();
    SendMessageW(g_picker.list, LB_RESETCONTENT, 0, 0);
    for (const WindowChoice& c : g_picker.choices) {
        std::wstring text = c.title;
        if (!c.processName.empty()) text += L"  -  " + c.processName;
        if (c.minimized) text += L"  (minimized)";
        SendMessageW(g_picker.list, LB_ADDSTRING, 0,
                     reinterpret_cast<LPARAM>(text.c_str()));
    }
    if (!g_picker.choices.empty())
        SendMessageW(g_picker.list, LB_SETCURSEL, 0, 0);
}

void pickerCommit(HWND hwnd) {
    LRESULT sel = SendMessageW(g_picker.list, LB_GETCURSEL, 0, 0);
    if (sel == LB_ERR || sel >= static_cast<LRESULT>(g_picker.choices.size())) return;
    g_picker.chosen = g_picker.choices[static_cast<size_t>(sel)].hwnd;
    g_picker.chosenTitle = g_picker.choices[static_cast<size_t>(sel)].title;
    g_picker.ok = true;
    g_picker.done = true;
    DestroyWindow(hwnd);
}

LRESULT CALLBACK pickerProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
        case WM_CREATE: {
            g_picker.list = CreateWindowW(
                L"LISTBOX", nullptr,
                WS_CHILD | WS_VISIBLE | WS_VSCROLL | WS_BORDER | LBS_NOTIFY,
                12, 12, 616, 320, hwnd,
                reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_PICKER_LIST)),
                g_instance, nullptr);
            CreateWindowW(L"BUTTON", L"Refresh",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 12, 344, 110, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_PICKER_REFRESH)),
                          g_instance, nullptr);
            CreateWindowW(L"BUTTON", L"Select window",
                          WS_CHILD | WS_VISIBLE | BS_DEFPUSHBUTTON, 360, 344, 130, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_PICKER_SELECT)),
                          g_instance, nullptr);
            CreateWindowW(L"BUTTON", L"Cancel",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 502, 344, 110, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_PICKER_CANCEL)),
                          g_instance, nullptr);
            pickerPopulate();
            return 0;
        }
        case WM_COMMAND: {
            int id = LOWORD(wParam);
            if (id == IDC_PICKER_REFRESH) pickerPopulate();
            else if (id == IDC_PICKER_SELECT) pickerCommit(hwnd);
            else if (id == IDC_PICKER_CANCEL) { g_picker.done = true; DestroyWindow(hwnd); }
            else if (id == IDC_PICKER_LIST && HIWORD(wParam) == LBN_DBLCLK) pickerCommit(hwnd);
            return 0;
        }
        case WM_CLOSE:
            g_picker.done = true;
            DestroyWindow(hwnd);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

// Modal picker: returns the chosen window (and its title), or nullptr.
HWND pickWindow(HWND owner, std::wstring& chosenTitle) {
    static bool registered = false;
    if (!registered) {
        WNDCLASSW wc{};
        wc.lpfnWndProc = pickerProc;
        wc.hInstance = g_instance;
        wc.lpszClassName = L"WordsHelperWindowPicker";
        wc.hCursor = LoadCursorW(nullptr, MAKEINTRESOURCEW(32512));
        wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
        RegisterClassW(&wc);
        registered = true;
    }
    g_picker = PickerState{};
    RECT orc;
    GetWindowRect(owner, &orc);
    int w = 640, h = 420;
    int x = orc.left + ((orc.right - orc.left) - w) / 2;
    int y = orc.top + ((orc.bottom - orc.top) - h) / 2;
    HWND dlg = CreateWindowExW(WS_EX_DLGMODALFRAME, L"WordsHelperWindowPicker",
                               L"Pick the game window", WS_POPUP | WS_CAPTION | WS_SYSMENU,
                               x, y, w, h, owner, nullptr, g_instance, nullptr);
    if (!dlg) return nullptr;
    EnableWindow(owner, FALSE);
    ShowWindow(dlg, SW_SHOW);
    MSG msg{};
    while (!g_picker.done && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    if (msg.message == WM_QUIT) PostQuitMessage(static_cast<int>(msg.wParam));
    EnableWindow(owner, TRUE);
    SetForegroundWindow(owner);
    chosenTitle = g_picker.chosenTitle;
    return g_picker.ok ? g_picker.chosen : nullptr;
}

// ---- live capture / solve ----

void refreshOverlay() {
    if (!g_liveActive || !g_liveDet.ok || !g_liveHasMove ||
        wordshelper::boardSignature(g_liveDet) != g_liveMoveSig) {
        g_overlay.hide();
        return;
    }
    wordshelper::RectD cs;
    if (!wordshelper::targetClientRectScreen(g_liveTarget, cs)) {
        g_overlay.hide();
        return;
    }
    g_overlay.showMove(cs, g_liveDet, g_liveImgW, g_liveImgH,
                       static_cast<int>(cs.width()), static_cast<int>(cs.height()),
                       g_liveMove);
}

// Runs on the live worker thread: capture one frame, detect, and — when
// the tracker sees a new settled board — solve it at natural pace.
void liveIteration(HWND mainHwnd, unsigned session, HWND target,
                   wordshelper::DictionarySet dicts) {
    auto frame = std::make_unique<LiveFrame>();
    frame->session = session;
    Image img;
    std::string error;
    if (!wordshelper::captureWindowClient(target, img, error)) {
        frame->captureError = error;
        frame->windowGone = !IsWindow(target);
        if (PostMessageW(mainHwnd, WM_LIVE_FRAME, 0,
                         reinterpret_cast<LPARAM>(frame.get())))
            frame.release();
        return;
    }
    frame->captureOk = true;
    frame->imgW = img.width;
    frame->imgH = img.height;
    Detection det = wordshelper::detectBoard(img);
    frame->detection = det;
    if (session == g_liveSession.load() && det.ok &&
        g_tracker.observe(wordshelper::boardSignature(det))) {
        Analysis a = wordshelper::analyzeImage(img, dicts);
        frame->analysis = std::make_unique<Analysis>(std::move(a));
        frame->solved = true;
        if (session == g_liveSession.load()) g_tracker.markHandled();
    } else if (session == g_liveSession.load() && !det.ok) {
        g_tracker.observe("");
    }
    if (PostMessageW(mainHwnd, WM_LIVE_FRAME, 0, reinterpret_cast<LPARAM>(frame.get())))
        frame.release();
}

void dispatchLiveIteration(HWND hwnd) {
    if (g_liveWorker.joinable()) g_liveWorker.join();
    g_liveBusy = true;
    unsigned session = g_liveSession.load();
    g_liveBusySession = session;
    HWND target = g_liveTarget;
    ensureDictionaries();
    wordshelper::DictionarySet dictCopy = g_dictSet;
    g_liveWorker = std::thread(liveIteration, hwnd, session, target, std::move(dictCopy));
}

void stopLive(HWND hwnd, const std::string& statusText) {
    if (!g_liveActive) return;
    g_liveActive = false;
    ++g_liveSession; // invalidate any in-flight iteration
    g_liveBusy = false;
    g_overlay.hide();
    if (g_liveWorker.joinable()) {
        // Let the in-flight iteration finish off the UI thread; its
        // frame carries a stale session and will be discarded.
        std::thread done(std::move(g_liveWorker));
        done.detach();
    }
    if (!statusText.empty()) setStatus(hwnd, statusText);
}

void startLive(HWND hwnd) {
    if (g_liveActive) return;
    if (!g_liveTarget) {
        std::wstring title;
        HWND picked = pickWindow(hwnd, title);
        if (!picked) {
            setStatus(hwnd, "Live needs a game window - pick one to start.");
            return;
        }
        g_liveTarget = picked;
        g_liveTargetTitle = title;
        refreshLiveLabel(hwnd);
    }
    ensureDictionaries();
    if (!g_dictAnyLoaded) {
        setStatus(hwnd, "Live solving needs words-scrabble.txt and words-wwf.txt "
                        "next to WordsHelper.exe - neither dictionary was found.");
        return;
    }
    ++g_liveSession;
    g_tracker.reset();
    g_liveDet = Detection{};
    g_liveHasMove = false;
    g_liveMoveSig.clear();
    g_liveTargetGone = false;
    g_liveTick = 0;
    g_liveBusy = false;
    g_liveActive = true;
    setStatus(hwnd, "Live: watching " + narrowStr(g_liveTargetTitle) +
                    " - the move appears over the game when a new board settles.");
}

// Keeps the overlay glued to the target window between captures.
void trackOverlay(HWND hwnd) {
    if (!g_liveActive) return;
    wordshelper::RectD cs;
    if (!wordshelper::targetClientRectScreen(g_liveTarget, cs)) {
        g_overlay.hide();
        if (!g_liveTargetGone) {
            g_liveTargetGone = true;
            setStatus(hwnd, "Live: the picked window is closed or minimized - "
                            "overlay hidden until it is back.");
        }
        return;
    }
    g_liveTargetGone = false;
    if (g_overlay.visible())
        g_overlay.trackTo(cs, static_cast<int>(cs.width()), static_cast<int>(cs.height()));
}

// ---- screenshot loading / analysis ----

void startAnalysis(HWND hwnd) {
    ensureDictionaries();
    g_analysis.reset();
    setReport(buildReport());
    InvalidateRect(g_imageView, nullptr, TRUE);
    setStatus(hwnd, "Analyzing screenshot...");
    EnableWindow(GetDlgItem(hwnd, IDC_OPEN), FALSE);
    if (g_worker.joinable()) g_worker.join();
    g_analyzing = true;
    Image imgCopy = g_image;
    wordshelper::DictionarySet dictCopy = g_dictSet;
    HWND target = hwnd;
    g_worker = std::thread([target, imgCopy, dictCopy]() mutable {
        Analysis* result = new Analysis(wordshelper::analyzeImage(imgCopy, dictCopy));
        if (!PostMessageW(target, WM_ANALYSIS_DONE, 0, reinterpret_cast<LPARAM>(result)))
            delete result;
    });
}

void openScreenshot(HWND hwnd, const std::wstring& path) {
    if (g_liveActive) stopLive(hwnd, "");
    Image img;
    if (!wordshelper::loadImage(narrowPath(path), img)) {
        g_analysis.reset();
        setReport("File: " + narrowPath(path) + "\n\nThat file could not be loaded as an image.\n");
        setStatus(hwnd, "Could not load that image file.");
        return;
    }
    g_image = img;
    size_t slash = path.find_last_of(L"\\/");
    g_fileName = narrowPath(slash == std::wstring::npos ? path : path.substr(slash + 1));
    if (g_bitmap) DeleteObject(g_bitmap);
    g_bitmap = bitmapFromImage(g_image);
    startAnalysis(hwnd);
}

void layoutChildren(HWND hwnd) {
    RECT rc;
    GetClientRect(hwnd, &rc);
    const int top = 252;
    const int margin = 16;
    const int reportW = 400;
    int h = rc.bottom - top - margin;
    if (h < 100) h = 100;
    int viewW = rc.right - reportW - 3 * margin;
    if (viewW < 200) viewW = 200;
    MoveWindow(g_imageView, margin, top, viewW, h, TRUE);
    MoveWindow(g_report, rc.right - reportW - margin, top, reportW, h, TRUE);
}

void createControls(HWND hwnd) {
    CreateWindowW(L"STATIC", L"Words Helper",
                  WS_CHILD | WS_VISIBLE, 16, 12, 360, 24, hwnd, nullptr, g_instance, nullptr);
    std::string ver = std::string("Version ") + WORDS_HELPER_VERSION;
    CreateWindowW(L"STATIC", widen(ver).c_str(),
                  WS_CHILD | WS_VISIBLE, 16, 38, 360, 20, hwnd, nullptr, g_instance, nullptr);
    CreateWindowW(L"STATIC", L"",
                  WS_CHILD | WS_VISIBLE, 16, 66, 240, 20, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHANNEL_LABEL)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Toggle channel",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 264, 62, 120, 26, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHANNEL_TOGGLE)), g_instance, nullptr);
    HWND autoBox = CreateWindowW(
        L"BUTTON", L"Auto-update",
        WS_CHILD | WS_VISIBLE | BS_AUTOCHECKBOX, 404, 62, 130, 26, hwnd,
        reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_AUTOUPDATE)), g_instance, nullptr);
    SendMessageW(autoBox, BM_SETCHECK, g_autoUpdate ? BST_CHECKED : BST_UNCHECKED, 0);
    CreateWindowW(L"BUTTON", L"Start live",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 16, 100, 110, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_START)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Stop live",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 138, 100, 110, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STOP)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Check for updates",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 260, 100, 144, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHECK_UPDATES)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Pick window...",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 416, 100, 130, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_PICK_WINDOW)), g_instance, nullptr);
    CreateWindowW(L"STATIC", L"",
                  WS_CHILD | WS_VISIBLE, 16, 138, 900, 20, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_LIVE_LABEL)), g_instance, nullptr);
    CreateWindowW(L"STATIC", L"Open a screenshot, or pick a game window and press Start live.",
                  WS_CHILD | WS_VISIBLE, 16, 162, 900, 20, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STATUS)), g_instance, nullptr);
    CreateWindowW(L"STATIC", L"",
                  WS_CHILD, 16, 190, 560, 22, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_UPDATE_BANNER)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Restart to update",
                  WS_CHILD | BS_PUSHBUTTON, 584, 186, 140, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_UPDATE_RESTART)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Later",
                  WS_CHILD | BS_PUSHBUTTON, 736, 186, 80, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_UPDATE_LATER)), g_instance, nullptr);
    CreateWindowW(L"BUTTON", L"Open screenshot...",
                  WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 16, 220, 160, 28, hwnd,
                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_OPEN)), g_instance, nullptr);
    CreateWindowW(L"STATIC", L"or drag and drop an image file onto this window",
                  WS_CHILD | WS_VISIBLE, 188, 226, 420, 20, hwnd, nullptr, g_instance, nullptr);
    g_imageView = CreateWindowExW(WS_EX_CLIENTEDGE, L"WordsHelperImageView", nullptr,
                                  WS_CHILD | WS_VISIBLE, 16, 252, 640, 460, hwnd,
                                  reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_IMAGE_VIEW)),
                                  g_instance, nullptr);
    g_report = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", L"No screenshot loaded yet.",
                               WS_CHILD | WS_VISIBLE | WS_VSCROLL | ES_MULTILINE |
                                   ES_READONLY | ES_AUTOVSCROLL,
                               672, 252, 400, 460, hwnd,
                               reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_REPORT)),
                               g_instance, nullptr);
    g_reportFont = CreateFontW(-13, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                               DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                               DEFAULT_QUALITY, FIXED_PITCH | FF_MODERN, L"Consolas");
    if (g_reportFont)
        SendMessageW(g_report, WM_SETFONT, reinterpret_cast<WPARAM>(g_reportFont), TRUE);
    DragAcceptFiles(hwnd, TRUE);
    refreshChannelLabel(hwnd);
    refreshLiveLabel(hwnd);
}

LRESULT CALLBACK wndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
        case WM_CREATE: {
            g_channel = wordshelper::loadChannel();
            g_autoUpdate = wordshelper::loadAutoUpdate();
            createControls(hwnd);
            g_overlay.create(g_instance);
            SetTimer(hwnd, IDT_LIVE_TRACK, 200, nullptr);
            PostMessageW(hwnd, WM_AUTOCHECK_START, 0, 0);
            return 0;
        }
        case WM_AUTOCHECK_START:
            startAutoCheck(hwnd);
            return 0;
        case WM_AUTOUPDATE_STAGED: {
            std::unique_ptr<StagedPayload> payload(
                reinterpret_cast<StagedPayload*>(lParam));
            g_stagedInfo = payload->info;
            g_stagedZip = payload->zipPath;
            g_updateStaged = true;
            tryShowUpdatePrompt(hwnd);
            setStatus(hwnd, "Update " + g_stagedInfo.latestVersion +
                            " downloaded and ready to install.");
            return 0;
        }
        case WM_AUTOUPDATE_FAILED: {
            std::unique_ptr<std::string> err(reinterpret_cast<std::string*>(lParam));
            setStatus(hwnd, "Auto-update check failed: " + *err);
            return 0;
        }
        case WM_TIMER:
            if (wParam == IDT_LIVE_TRACK && g_liveActive) {
                trackOverlay(hwnd);
                if (++g_liveTick % kLiveTicksPerCapture == 0 && !g_liveBusy &&
                    g_liveTarget)
                    dispatchLiveIteration(hwnd);
            }
            return 0;
        case WM_LIVE_FRAME: {
            std::unique_ptr<LiveFrame> frame(reinterpret_cast<LiveFrame*>(lParam));
            if (frame->session == g_liveBusySession) g_liveBusy = false;
            if (frame->session != g_liveSession.load() || !g_liveActive) return 0;
            if (!frame->captureOk) {
                if (frame->windowGone) {
                    stopLive(hwnd, "Live stopped: the picked window closed.");
                } else {
                    setStatus(hwnd, "Live: " + frame->captureError + ".");
                }
                return 0;
            }
            g_liveDet = frame->detection;
            g_liveImgW = frame->imgW;
            g_liveImgH = frame->imgH;
            if (!frame->detection.ok) {
                g_overlay.hide();
                setStatus(hwnd, "Live: no board found in the picked window right now.");
                return 0;
            }
            if (frame->solved && frame->analysis) {
                const Analysis& a = *frame->analysis;
                if (a.status == AnalysisStatus::Ok && a.move) {
                    g_liveMove = *a.move;
                    g_liveHasMove = true;
                    g_liveMoveSig = wordshelper::boardSignature(a.detection);
                    setStatus(hwnd, "Live: best move " + a.move->word + " - " +
                                    std::to_string(a.move->score) + " pts (" +
                                    a.dictionaryName + ").");
                } else {
                    g_liveHasMove = false;
                    g_liveMoveSig.clear();
                    setStatus(hwnd, "Live: " + a.message);
                }
            }
            refreshOverlay();
            tryShowUpdatePrompt(hwnd); // a solve just finished; a staged
                                        // update prompt may proceed now
            return 0;
        }
        case WM_SIZE:
            layoutChildren(hwnd);
            return 0;
        case WM_GETMINMAXINFO: {
            MINMAXINFO* mmi = reinterpret_cast<MINMAXINFO*>(lParam);
            mmi->ptMinTrackSize.x = 900;
            mmi->ptMinTrackSize.y = 680;
            return 0;
        }
        case WM_DROPFILES: {
            HDROP drop = reinterpret_cast<HDROP>(wParam);
            wchar_t buf[MAX_PATH];
            if (DragQueryFileW(drop, 0, buf, MAX_PATH) > 0) openScreenshot(hwnd, buf);
            DragFinish(drop);
            return 0;
        }
        case WM_ANALYSIS_DONE: {
            g_analyzing = false;
            g_analysis.reset(reinterpret_cast<Analysis*>(lParam));
            EnableWindow(GetDlgItem(hwnd, IDC_OPEN), TRUE);
            setReport(buildReport());
            if (g_analysis) setStatus(hwnd, g_analysis->message);
            InvalidateRect(g_imageView, nullptr, TRUE);
            tryShowUpdatePrompt(hwnd); // prompt waits for analysis to end
            return 0;
        }
        case WM_COMMAND: {
            int id = LOWORD(wParam);
            if (id == IDC_CHANNEL_TOGGLE) {
                g_channel = (g_channel == Channel::Beta) ? Channel::Stable : Channel::Beta;
                wordshelper::saveChannel(g_channel);
                refreshChannelLabel(hwnd);
                setStatus(hwnd, "Update channel set to " + wordshelper::channelName(g_channel));
            } else if (id == IDC_AUTOUPDATE) {
                bool on = SendMessageW(GetDlgItem(hwnd, IDC_AUTOUPDATE), BM_GETCHECK, 0, 0) ==
                          BST_CHECKED;
                g_autoUpdate = on;
                wordshelper::saveAutoUpdate(on);
                if (on) {
                    g_updateDismissed = false;
                    if (g_updateStaged) tryShowUpdatePrompt(hwnd);
                    else startAutoCheck(hwnd);
                    setStatus(hwnd, "Auto-update on: Words Helper checks for updates on launch.");
                } else {
                    showUpdateBanner(hwnd, false);
                    setStatus(hwnd, "Auto-update off: use Check for updates to update manually.");
                }
            } else if (id == IDC_UPDATE_RESTART) {
                std::string error;
                if (wordshelper::applyStagedUpdate(g_stagedZip, error)) {
                    DestroyWindow(hwnd); // exit so the helper can replace files
                } else {
                    setStatus(hwnd, "Update failed: " + error);
                }
            } else if (id == IDC_UPDATE_LATER) {
                g_updateDismissed = true;
                showUpdateBanner(hwnd, false);
                setStatus(hwnd, "Update postponed until the next launch.");
            } else if (id == IDC_PICK_WINDOW) {
                std::wstring title;
                HWND picked = pickWindow(hwnd, title);
                if (picked) {
                    bool wasLive = g_liveActive;
                    if (wasLive) stopLive(hwnd, "");
                    g_liveTarget = picked;
                    g_liveTargetTitle = title;
                    refreshLiveLabel(hwnd);
                    setStatus(hwnd, wasLive
                                        ? "Live window changed - press Start live to resume."
                                        : "Live window picked: " + narrowStr(title) +
                                              " - press Start live when the game is up.");
                }
            } else if (id == IDC_START) {
                startLive(hwnd);
            } else if (id == IDC_STOP) {
                stopLive(hwnd, "Live stopped.");
            } else if (id == IDC_OPEN) {
                wchar_t buf[MAX_PATH] = L"";
                OPENFILENAMEW ofn{};
                ofn.lStructSize = sizeof(ofn);
                ofn.hwndOwner = hwnd;
                ofn.lpstrFilter = L"Image files (*.png;*.jpg;*.jpeg;*.bmp)\0*.png;*.jpg;*.jpeg;*.bmp\0"
                                  L"All files (*.*)\0*.*\0";
                ofn.lpstrFile = buf;
                ofn.nMaxFile = MAX_PATH;
                ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST;
                if (GetOpenFileNameW(&ofn)) openScreenshot(hwnd, buf);
            } else if (id == IDC_CHECK_UPDATES) {
                setStatus(hwnd, "Checking for updates...");
                wordshelper::UpdateInfo info =
                    wordshelper::checkForUpdates(g_channel, WORDS_HELPER_VERSION);
                if (!info.ok) {
                    setStatus(hwnd, "Update check failed: " + info.error);
                } else if (!info.updateAvailable) {
                    setStatus(hwnd, "Words Helper is up to date (" +
                                    std::string(WORDS_HELPER_VERSION) + ").");
                } else {
                    std::string prompt = "Version " + info.latestVersion +
                                         " is available. Download and install it now?";
                    if (MessageBoxW(hwnd, widen(prompt).c_str(), L"Words Helper update",
                                    MB_YESNO | MB_ICONQUESTION) == IDYES) {
                        std::string error;
                        if (wordshelper::downloadAndApply(info, error)) {
                            DestroyWindow(hwnd); // exit so the helper can replace files
                        } else {
                            setStatus(hwnd, "Update failed: " + error);
                        }
                    } else {
                        setStatus(hwnd, "Update postponed.");
                    }
                }
            }
            return 0;
        }
        case WM_DESTROY:
            KillTimer(hwnd, IDT_LIVE_TRACK);
            g_liveActive = false;
            ++g_liveSession;
            if (g_liveWorker.joinable()) g_liveWorker.join();
            if (g_worker.joinable()) g_worker.join();
            if (g_updateThread.joinable()) g_updateThread.detach();
            g_overlay.destroy();
            if (g_bitmap) DeleteObject(g_bitmap);
            if (g_reportFont) DeleteObject(g_reportFont);
            PostQuitMessage(0);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

} // namespace

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE, PWSTR, int nCmdShow) {
    g_instance = hInstance;
    // Physical pixels everywhere: capture, client rects, and the overlay
    // all agree on geometry regardless of display scaling.
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    const wchar_t* cls = L"WordsHelperMainWindow";
    WNDCLASSW wc{};
    wc.lpfnWndProc = wndProc;
    wc.hInstance = hInstance;
    wc.lpszClassName = cls;
    wc.hCursor = LoadCursorW(nullptr, MAKEINTRESOURCEW(32512)) /* IDC_ARROW */;
    wc.hbrBackground = reinterpret_cast<HBRUSH>(COLOR_WINDOW + 1);
    RegisterClassW(&wc);
    WNDCLASSW vc{};
    vc.lpfnWndProc = imageViewProc;
    vc.hInstance = hInstance;
    vc.lpszClassName = L"WordsHelperImageView";
    vc.hCursor = LoadCursorW(nullptr, MAKEINTRESOURCEW(32512));
    RegisterClassW(&vc);
    HWND hwnd = CreateWindowExW(0, cls, L"Words Helper",
                                WS_OVERLAPPEDWINDOW, CW_USEDEFAULT, CW_USEDEFAULT,
                                1160, 860, nullptr, nullptr, hInstance, nullptr);
    if (!hwnd) return 1;
    ShowWindow(hwnd, nCmdShow);
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    return 0;
}

#endif // _WIN32
