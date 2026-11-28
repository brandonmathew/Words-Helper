// WordsHelper: minimal Win32 front end for Stage 1.
// Shows the app name and version, the persisted update channel with a
// Stable/Beta toggle, Start/Stop placeholders (capture arrives in a
// later stage), and a Check for updates button wired to the updater.
#ifdef _WIN32

#define NOMINMAX
#include <windows.h>

#include <string>

#include "updater.h"
#include "version.h"

namespace {

using wordshelper::Channel;

constexpr int IDC_CHANNEL_TOGGLE = 1001;
constexpr int IDC_START = 1002;
constexpr int IDC_STOP = 1003;
constexpr int IDC_CHECK_UPDATES = 1004;
constexpr int IDC_STATUS = 1005;
constexpr int IDC_CHANNEL_LABEL = 1006;

Channel g_channel = Channel::Beta;
bool g_running = false;

std::wstring widen(const std::string& s) { return std::wstring(s.begin(), s.end()); }

void setStatus(HWND hwnd, const std::string& text) {
    SetWindowTextW(GetDlgItem(hwnd, IDC_STATUS), widen(text).c_str());
}

void refreshChannelLabel(HWND hwnd) {
    std::string label = "Update channel: " + wordshelper::channelName(g_channel);
    SetWindowTextW(GetDlgItem(hwnd, IDC_CHANNEL_LABEL), widen(label).c_str());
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
                          WS_CHILD | WS_VISIBLE, 16, 142, 368, 40, hwnd,
                          reinterpret_cast<HMENU>(static_cast<INT_PTR>(IDC_STATUS)), nullptr, nullptr);
            refreshChannelLabel(hwnd);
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
    RegisterClassW(&wc);
    HWND hwnd = CreateWindowExW(0, cls, L"Words Helper",
                                WS_OVERLAPPEDWINDOW, CW_USEDEFAULT, CW_USEDEFAULT,
                                420, 240, nullptr, nullptr, hInstance, nullptr);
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
