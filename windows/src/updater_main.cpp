// WordsHelperUpdater: helper process that applies a downloaded update.
//
// Usage: WordsHelperUpdater.exe <mainExePath> <zipPath> <targetDir>
//
// Waits for the main process to exit, extracts the zip over the install
// directory, deletes the zip, and relaunches the main executable.
// Zip extraction uses the in-tree stored+deflate extractor (zip_extract).
#include "zip_extract.h"

#include <cstdio>
#include <filesystem>
#include <string>
#include <thread>
#include <chrono>

#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#endif

namespace {

bool processAlive(const std::string& exePath) {
#ifdef _WIN32
    // Poll by trying to open every process and compare image paths is
    // heavy; the main app signals exit simply by terminating, and it has
    // already exited by the time it launches this helper in practice.
    // As a robust wait, try to open the exe for exclusive write: while
    // the image is running, the file is locked by the loader.
    HANDLE h = CreateFileA(exePath.c_str(), GENERIC_WRITE, 0, nullptr,
                           OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return true;
    CloseHandle(h);
    return false;
#else
    (void)exePath;
    return false;
#endif
}

} // namespace

int main(int argc, char** argv) {
    if (argc != 4) {
        std::fprintf(stderr, "usage: WordsHelperUpdater <mainExePath> <zipPath> <targetDir>\n");
        return 2;
    }
    std::string mainExe = argv[1];
    std::string zipPath = argv[2];
    std::string targetDir = argv[3];

    // Clear stale ".old" files left by a previous update's rename-aside
    // (see zip_extract.h): the processes that were running from those
    // copies are gone by now. Best effort — a leftover that still
    // cannot be removed is harmless.
    {
        std::error_code ec;
        std::filesystem::remove(mainExe + ".old", ec);
        ec.clear();
        std::filesystem::remove(
            std::filesystem::path(targetDir) / "WordsHelperUpdater.exe.old", ec);
    }

    // Wait (up to ~30 s) for the main process to release its image.
    for (int i = 0; i < 300 && processAlive(mainExe); ++i)
        std::this_thread::sleep_for(std::chrono::milliseconds(100));

    std::string error;
    if (!wordshelper::extractZip(zipPath, targetDir, &error)) {
        std::fprintf(stderr, "update failed: %s\n", error.c_str());
        return 1;
    }
    std::remove(zipPath.c_str());

#ifdef _WIN32
    STARTUPINFOA si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    std::string cmd = "\"" + mainExe + "\"";
    if (CreateProcessA(nullptr, cmd.data(), nullptr, nullptr, FALSE, 0, nullptr,
                       targetDir.c_str(), &si, &pi)) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }
#endif
    return 0;
}
