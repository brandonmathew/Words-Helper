// WordsHelper: Win32 front end.
//
// Stage 1: app name/version, persisted update channel with a Stable/Beta
// toggle, Start/Stop placeholders, and a Check for updates button wired
// to the updater.
//
// Stage 2 app integration: an offline screenshot test flow. Open a
// screenshot (file picker or drag-and-drop) and the app runs the same
// detect -> solve path as the CLI harness (app_flow.cpp): the image is
// shown with the detected board outlined and the best move's cells
// highlighted, and a text panel shows the detected board, rack, and the
// suggested move — or an honest explanation when no board, no readable
// rack, or no legal move is found.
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
#include "updater.h"
#include "version.h"

namespace {

using wordshelper::Channel;
using wordshelper::Analysis;
using wordshelper::AnalysisStatus;
using wordshelper::Detection;
using wordshelper::Image;

constexpr int IDC_CHANNEL_TOGGLE = 1001;
constexpr int IDC_START = 1002;
constexpr int IDC_STOP = 1003;
constexpr int IDC_CHECK_UPDATES = 1004;
constexpr int IDC_STATUS = 1005;
constexpr int IDC_CHANNEL_LABEL = 1006;
constexpr int IDC_OPEN = 1007;
constexpr int IDC_IMAGE_VIEW = 1008;
constexpr int IDC_REPORT = 1009;

constexpr UINT WM_ANALYSIS_DONE = WM_APP + 1;

Channel g_channel = Channel::Beta;
bool g_running = false;

HWND g_imageView = nullptr;
HWND g_report = nullptr;
HFONT g_reportFont = nullptr;

Image g_image;                 // decoded screenshot (empty until one loads)
HBITMAP g_bitmap = nullptr;    // display copy of g_image
std::string g_fileName;        // display name of the loaded file
std::unique_ptr<Analysis> g_analysis;

std::vector<std::string> g_dictionary;
bool g_dictTried = false;
bool g_dictLoaded = false;

std::thread g_worker;
std::atomic<bool> g_analyzing{false};

std::wstring widen(const std::string& s) { return std::wstring(s.begin(), s.end()); }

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

void ensureDictionary() {
    if (g_dictTried) return;
    g_dictTried = true;
    std::wstring dir = exeDirectory();
    const std::wstring candidates[] = {dir + L"\\words.txt", dir + L"\\dictionary\\words.txt",
                                       L"words.txt"};
    std::string error;
    for (const std::wstring& cand : candidates) {
        std::vector<std::string> words;
        if (wordshelper::loadDictionaryFile(narrowPath(cand), words, error)) {
            g_dictionary = std::move(words);
            g_dictLoaded = true;
            return;
        }
    }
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
    if (!g_dictLoaded) {
        ss << "NOTE: the dictionary file words.txt was not found next to "
              "WordsHelper.exe, so no move can be suggested. Detection "
              "results are still shown.\n\n";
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
    if (g_dictLoaded) ss << "Dictionary: ENABLE1, " << a.dictionaryWords << " words\n";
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

// ---- screenshot loading / analysis ----

void startAnalysis(HWND hwnd) {
    ensureDictionary();
    g_analysis.reset();
    setReport(buildReport());
    InvalidateRect(g_imageView, nullptr, TRUE);
    setStatus(hwnd, "Analyzing screenshot...");
    EnableWindow(GetDlgItem(hwnd, IDC_OPEN), FALSE);
    if (g_worker.joinable()) g_worker.join();
    g_analyzing = true;
    Image imgCopy = g_image;
    std::vector<std::string> dictCopy = g_dictLoaded ? g_dictionary : std::vector<std::string>();
    HWND target = hwnd;
    g_worker = std::thread([target, imgCopy, dictCopy]() mutable {
        Analysis* result = new Analysis(wordshelper::analyzeImage(imgCopy, dictCopy));
        if (!PostMessageW(target, WM_ANALYSIS_DONE, 0, reinterpret_cast<LPARAM>(result)))
            delete result;
    });
}

void openScreenshot(HWND hwnd, const std::wstring& path) {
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
    const int top = 196;
    const int margin = 16;
    const int reportW = 400;
    int h = rc.bottom - top - margin;
    if (h < 100) h = 100;
    int viewW = rc.right - reportW - 3 * margin;
    if (viewW < 200) viewW = 200;
    MoveWindow(g_imageView, margin, top, viewW, h, TRUE);
    MoveWindow(g_report, rc.right - reportW - margin, top, reportW, h, TRUE);
}

LRESULT CALLBACK wndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
        case WM_CREATE: {
            g_channel = wordshelper::loadChannel();
            CreateWindowW(L"STATIC", L"Words Helper",
                          WS_CHILD | WS_VISIBLE, 16, 12, 360, 24, hwnd, nullptr, nullptr, nullptr);
            std::string ver = std::string("Version ") + WORDS_HELPER_VERSION;
            CreateWindowW(L"STATIC", widen(ver).c_str(),
                          WS_CHILD | WS_VISIBLE, 16, 38, 360, 20, hwnd, nullptr, nullptr, nullptr);
            CreateWindowW(L"STATIC", L"",
                          WS_CHILD | WS_VISIBLE, 16, 66, 240, 20, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHANNEL_LABEL)), nullptr, nullptr);
            CreateWindowW(L"BUTTON", L"Toggle channel",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 264, 62, 120, 26, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHANNEL_TOGGLE)), nullptr, nullptr);
            CreateWindowW(L"BUTTON", L"Start",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 16, 100, 100, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_START)), nullptr, nullptr);
            CreateWindowW(L"BUTTON", L"Stop",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 128, 100, 100, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STOP)), nullptr, nullptr);
            CreateWindowW(L"BUTTON", L"Check for updates",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 240, 100, 144, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_CHECK_UPDATES)), nullptr, nullptr);
            CreateWindowW(L"STATIC", L"Capture arrives in a later stage",
                          WS_CHILD | WS_VISIBLE, 16, 142, 500, 20, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STATUS)), nullptr, nullptr);
            CreateWindowW(L"BUTTON", L"Open screenshot...",
                          WS_CHILD | WS_VISIBLE | BS_PUSHBUTTON, 16, 164, 160, 28, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_OPEN)), nullptr, nullptr);
            CreateWindowW(L"STATIC", L"or drag and drop an image file onto this window",
                          WS_CHILD | WS_VISIBLE, 188, 170, 420, 20, hwnd, nullptr, nullptr, nullptr);
            g_imageView = CreateWindowExW(WS_EX_CLIENTEDGE, L"WordsHelperImageView", nullptr,
                                          WS_CHILD | WS_VISIBLE, 16, 196, 640, 520, hwnd,
                                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_IMAGE_VIEW)),
                                          nullptr, nullptr);
            g_report = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", L"No screenshot loaded yet.",
                                       WS_CHILD | WS_VISIBLE | WS_VSCROLL | ES_MULTILINE |
                                           ES_READONLY | ES_AUTOVSCROLL,
                                       672, 196, 400, 520, hwnd,
                                       reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_REPORT)),
                                       nullptr, nullptr);
            g_reportFont = CreateFontW(-13, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                                       DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                                       DEFAULT_QUALITY, FIXED_PITCH | FF_MODERN, L"Consolas");
            if (g_reportFont)
                SendMessageW(g_report, WM_SETFONT, reinterpret_cast<WPARAM>(g_reportFont), TRUE);
            DragAcceptFiles(hwnd, TRUE);
            refreshChannelLabel(hwnd);
            return 0;
        }
        case WM_SIZE:
            layoutChildren(hwnd);
            return 0;
        case WM_GETMINMAXINFO: {
            MINMAXINFO* mmi = reinterpret_cast<MINMAXINFO*>(lParam);
            mmi->ptMinTrackSize.x = 900;
            mmi->ptMinTrackSize.y = 620;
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
            return 0;
        }
        case WM_COMMAND: {
            int id = LOWORD(wParam);
            if (id == IDC_CHANNEL_TOGGLE) {
                g_channel = (g_channel == Channel::Beta) ? Channel::Stable : Channel::Beta;
                wordshelper::saveChannel(g_channel);
                refreshChannelLabel(hwnd);
                setStatus(hwnd, "Update channel set to " + wordshelper::channelName(g_channel));
            } else if (id == IDC_START) {
                g_running = true;
                setStatus(hwnd, "Capture arrives in a later stage");
            } else if (id == IDC_STOP) {
                g_running = false;
                setStatus(hwnd, "Capture arrives in a later stage");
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
            if (g_worker.joinable()) g_worker.join();
            if (g_bitmap) DeleteObject(g_bitmap);
            if (g_reportFont) DeleteObject(g_reportFont);
            PostQuitMessage(0);
            return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

} // namespace

int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE, PWSTR, int nCmdShow) {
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
                                1160, 800, nullptr, nullptr, hInstance, nullptr);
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
