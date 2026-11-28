// Updater tests: the decision logic (Stage 3) — version comparison,
// release selection per channel (newer / older / equal, drafts, asset
// pairing), the persisted-settings INI helpers, and the auto-update
// prompt gating — plus the update helper's zip extraction (issue
// #29): a blocked entry must never silently drop the entries behind
// it, and an entry whose target is locked (a running program image)
// is replaced via rename-aside. Zip cases build tiny stored-method
// archives in a temp directory; no network.
//
//   updater_tests
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include "updater.h"
#include "zip_extract.h"

namespace {

using namespace wordshelper;

int g_failures = 0;
int g_passes = 0;

void check(bool ok, const std::string& what) {
    if (ok) { ++g_passes; std::cout << "PASS " << what << "\n"; }
    else { ++g_failures; std::cout << "FAIL " << what << "\n"; }
}

// A small releases document: a draft (must be ignored), two betas, and
// one stable release. The newest beta also carries an APK asset and a
// stray .sha256 to exercise asset pairing.
const char* kReleases = R"JSON([
  {"tag_name": "v9.9.9", "draft": true, "prerelease": true,
   "assets": [{"name": "WordsHelper-9.9.9.zip", "browser_download_url": "https://example.invalid/draft.zip"}]},
  {"tag_name": "v1.0.0-beta.5", "draft": false, "prerelease": true,
   "assets": [
     {"name": "WordsHelper-1.0.0-beta.5.apk", "browser_download_url": "https://example.invalid/b5.apk"},
     {"name": "WordsHelper-1.0.0-beta.5.zip.sha256", "browser_download_url": "https://example.invalid/b5.zip.sha256"},
     {"name": "WordsHelper-1.0.0-beta.5.zip", "browser_download_url": "https://example.invalid/b5.zip"}
   ]},
  {"tag_name": "v1.0.0-beta.4", "draft": false, "prerelease": true,
   "assets": [
     {"name": "WordsHelper-1.0.0-beta.4.zip", "browser_download_url": "https://example.invalid/b4.zip"},
     {"name": "WordsHelper-1.0.0-beta.4.zip.sha256", "browser_download_url": "https://example.invalid/b4.zip.sha256"}
   ]},
  {"tag_name": "v0.9.0", "draft": false, "prerelease": false,
   "assets": [
     {"name": "WordsHelper-0.9.0.zip", "browser_download_url": "https://example.invalid/s090.zip"},
     {"name": "WordsHelper-0.9.0.zip.sha256", "browser_download_url": "https://example.invalid/s090.zip.sha256"}
   ]}
])JSON";

// ---- zip extraction (issue #29) ----

// Builds a minimal stored-method (no compression) zip. The extractor
// does not verify CRCs, so the CRC fields are left zero.
void put16(std::string& out, uint16_t v) {
    out += static_cast<char>(v & 0xff);
    out += static_cast<char>((v >> 8) & 0xff);
}
void put32(std::string& out, uint32_t v) {
    put16(out, static_cast<uint16_t>(v & 0xffff));
    put16(out, static_cast<uint16_t>((v >> 16) & 0xffff));
}

std::string buildStoredZip(const std::vector<std::pair<std::string, std::string>>& entries) {
    std::string zip, central;
    for (const auto& [name, content] : entries) {
        uint32_t localOff = static_cast<uint32_t>(zip.size());
        put32(zip, 0x04034b50u);
        put16(zip, 20); put16(zip, 0); put16(zip, 0); // version, flags, stored
        put16(zip, 0); put16(zip, 0);                 // time, date
        put32(zip, 0);                                // crc (unchecked)
        put32(zip, static_cast<uint32_t>(content.size()));
        put32(zip, static_cast<uint32_t>(content.size()));
        put16(zip, static_cast<uint16_t>(name.size()));
        put16(zip, 0);                                // extra len
        zip += name;
        zip += content;
        put32(central, 0x02014b50u);
        put16(central, 20); put16(central, 20);
        put16(central, 0); put16(central, 0);
        put16(central, 0); put16(central, 0);
        put32(central, 0);
        put32(central, static_cast<uint32_t>(content.size()));
        put32(central, static_cast<uint32_t>(content.size()));
        put16(central, static_cast<uint16_t>(name.size()));
        put16(central, 0); put16(central, 0);         // extra, comment
        put16(central, 0); put16(central, 0);         // disk, internal attrs
        put32(central, 0);                            // external attrs
        put32(central, localOff);
        central += name;
    }
    uint32_t cdOff = static_cast<uint32_t>(zip.size());
    zip += central;
    put32(zip, 0x06054b50u);
    put16(zip, 0); put16(zip, 0);
    put16(zip, static_cast<uint16_t>(entries.size()));
    put16(zip, static_cast<uint16_t>(entries.size()));
    put32(zip, static_cast<uint32_t>(central.size()));
    put32(zip, cdOff);
    put16(zip, 0);
    return zip;
}

std::string readAll(const std::filesystem::path& path) {
    std::ifstream in(path, std::ios::binary);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

void writeAll(const std::filesystem::path& path, const std::string& data) {
    std::ofstream out(path, std::ios::binary);
    out << data;
}

// Runs one extraction case in a fresh temp subdirectory and returns
// the directory so the caller can inspect the resulting state.
std::filesystem::path zipCaseDir(const std::string& name) {
    std::filesystem::path dir =
        std::filesystem::temp_directory_path() / ("wordshelper-zip-" + name);
    std::filesystem::remove_all(dir);
    std::filesystem::create_directories(dir);
    return dir;
}

bool extractFrom(const std::filesystem::path& dir, const std::string& zipBytes,
                 std::string& error) {
    std::filesystem::path zipPath = dir / "update.zip";
    writeAll(zipPath, zipBytes);
    std::filesystem::path dest = dir / "install";
    std::filesystem::create_directories(dest);
    return extractZip(zipPath.string(), dest.string(), &error);
}

void zipTests() {
    // Baseline: every entry extracts with its exact contents.
    {
        auto dir = zipCaseDir("basic");
        std::string err;
        bool ok = extractFrom(dir, buildStoredZip({{"a.txt", "alpha"},
                                                   {"b.txt", "beta"},
                                                   {"c.txt", "gamma"}}),
                              err);
        auto inst = dir / "install";
        check(ok, "zip: plain archive extracts");
        check(readAll(inst / "a.txt") == "alpha" && readAll(inst / "b.txt") == "beta" &&
                  readAll(inst / "c.txt") == "gamma",
              "zip: all entries land with exact contents");
        std::filesystem::remove_all(dir);
    }
    // A blocked middle entry (its target path is a directory — the
    // stand-in for a target that cannot be opened for writing) is
    // replaced via rename-aside, and the entries around it still land.
    {
        auto dir = zipCaseDir("blocked");
        auto inst = dir / "install";
        std::filesystem::create_directories(inst / "blocked.txt");
        std::string err;
        bool ok = extractFrom(dir, buildStoredZip({{"a.txt", "alpha"},
                                                   {"blocked.txt", "replacement"},
                                                   {"c.txt", "gamma"}}),
                              err);
        check(ok, "zip: blocked entry does not fail the archive (" + err + ")");
        check(readAll(inst / "a.txt") == "alpha" && readAll(inst / "c.txt") == "gamma",
              "zip: entries around the blocked one still land");
        check(std::filesystem::is_regular_file(inst / "blocked.txt") &&
                  readAll(inst / "blocked.txt") == "replacement",
              "zip: blocked entry is written in place of the renamed-aside target");
        check(std::filesystem::is_directory(inst / "blocked.txt.old"),
              "zip: the unwritable target was renamed aside to .old");
        std::filesystem::remove_all(dir);
    }
    // A truly unwritable entry (rename-aside impossible: the .old
    // path is occupied by a non-empty directory) is reported — but
    // the entries AFTER it are still extracted. This is the exact
    // issue-#29 failure shape: the old extractor aborted at the bad
    // entry and silently dropped everything behind it.
    {
        auto dir = zipCaseDir("hardfail");
        auto inst = dir / "install";
        std::filesystem::create_directories(inst / "blocked.txt");
        std::filesystem::create_directories(inst / "blocked.txt.old");
        writeAll(inst / "blocked.txt.old" / "occupant.txt", "x");
        std::string err;
        bool ok = extractFrom(dir, buildStoredZip({{"a.txt", "alpha"},
                                                   {"blocked.txt", "replacement"},
                                                   {"c.txt", "gamma"}}),
                              err);
        check(!ok, "zip: unwritable entry makes extraction report failure");
        check(err.find("blocked.txt") != std::string::npos,
              "zip: the failure names the entry (" + err + ")");
        check(readAll(inst / "a.txt") == "alpha" && readAll(inst / "c.txt") == "gamma",
              "zip: entries after the failed one are still extracted");
        std::filesystem::remove_all(dir);
    }
    // The beta.9 layout with the updater's own image locked: entries
    // are the two executables followed by a data file, and the
    // updater exe's target cannot be opened for writing (directory
    // stand-in). All three files must land.
    {
        auto dir = zipCaseDir("selfupdate");
        auto inst = dir / "install";
        std::filesystem::create_directories(inst / "WordsHelperUpdater.exe");
        std::string err;
        bool ok = extractFrom(dir, buildStoredZip({{"WordsHelper.exe", "new-main"},
                                                   {"WordsHelperUpdater.exe", "new-updater"},
                                                   {"words-wwf.txt", "wordlist"}}),
                              err);
        check(ok, "zip: self-update layout extracts fully (" + err + ")");
        check(readAll(inst / "WordsHelper.exe") == "new-main" &&
                  readAll(inst / "WordsHelperUpdater.exe") == "new-updater" &&
                  readAll(inst / "words-wwf.txt") == "wordlist",
              "zip: data file behind the locked updater image still lands");
        std::filesystem::remove_all(dir);
    }
}

} // namespace

int main() {
    // Version comparison: ordering, equality, prerelease rules.
    check(compareVersions("1.0.0-beta.5", "1.0.0-beta.4") > 0, "beta.5 newer than beta.4");
    check(compareVersions("1.0.0-beta.4", "1.0.0-beta.5") < 0, "beta.4 older than beta.5");
    check(compareVersions("1.0.0-beta.5", "1.0.0-beta.5") == 0, "same version compares equal");
    check(compareVersions("1.0.0", "1.0.0-beta.9") > 0, "release newer than its prereleases");
    check(compareVersions("1.0.0-beta.9", "1.0.0") < 0, "prerelease older than its release");
    check(compareVersions("1.0.0-beta.10", "1.0.0-beta.2") > 0, "beta.10 newer than beta.2 (numeric)");
    check(compareVersions("2.0.0", "1.9.9") > 0, "major version ordering");
    check(compareVersions("v1.0.1", "1.0.0") > 0, "leading v ignored, patch ordering");
    check(compareVersions("1.0.0", "1.0.0") == 0, "release equality");

    // Release selection per channel.
    UpdateInfo beta = selectUpdate(kReleases, Channel::Beta, "1.0.0-beta.4");
    check(beta.ok && beta.updateAvailable, "Beta channel: update available from beta.4");
    check(beta.latestVersion == "1.0.0-beta.5", "Beta channel: newest beta picked, draft ignored");
    check(beta.assetName == "WordsHelper-1.0.0-beta.5.zip", "Beta channel: zip asset picked over apk");
    check(beta.assetUrl == "https://example.invalid/b5.zip", "Beta channel: zip URL");
    check(beta.sha256Url == "https://example.invalid/b5.zip.sha256",
          "Beta channel: matching .sha256 asset paired");

    UpdateInfo current = selectUpdate(kReleases, Channel::Beta, "1.0.0-beta.5");
    check(current.ok && !current.updateAvailable, "equal version: no update offered");

    UpdateInfo ahead = selectUpdate(kReleases, Channel::Beta, "1.0.0-beta.6");
    check(ahead.ok && !ahead.updateAvailable, "current ahead of newest: no update offered");

    UpdateInfo stable = selectUpdate(kReleases, Channel::Stable, "0.8.0");
    check(stable.ok && stable.updateAvailable && stable.latestVersion == "0.9.0",
          "Stable channel: prereleases skipped, stable picked");

    UpdateInfo stableCurrent = selectUpdate(kReleases, Channel::Stable, "1.0.0-beta.5");
    check(stableCurrent.ok && !stableCurrent.updateAvailable,
          "Stable channel: no stable newer than a beta current version");

    UpdateInfo broken = selectUpdate("not json", Channel::Beta, "1.0.0");
    check(!broken.ok && !broken.updateAvailable, "unparseable response: check fails cleanly");

    // A newer release without a Windows zip is not an update.
    const char* noZip = R"JSON([
      {"tag_name": "v2.0.0", "draft": false, "prerelease": true,
       "assets": [{"name": "WordsHelper-2.0.0.apk", "browser_download_url": "https://example.invalid/a.apk"}]}
    ])JSON";
    UpdateInfo nz = selectUpdate(noZip, Channel::Beta, "1.0.0");
    check(nz.ok && !nz.updateAvailable, "newer release without a zip asset: no update");

    // INI helpers behind the persisted settings.
    check(iniValue("channel=Stable\nautoupdate=Off\n", "channel") == "Stable",
          "iniValue reads an existing key");
    check(iniValue("channel=Stable\n", "autoupdate").empty(), "iniValue missing key is empty");
    check(iniValue("channel=Beta\r\nautoupdate=On\r\n", "autoupdate") == "On",
          "iniValue tolerates CRLF");
    std::string set1 = iniSet("channel=Beta\n", "autoupdate", "Off");
    check(iniValue(set1, "channel") == "Beta" && iniValue(set1, "autoupdate") == "Off",
          "iniSet appends a new key and preserves others");
    std::string set2 = iniSet(set1, "channel", "Stable");
    check(iniValue(set2, "channel") == "Stable" && iniValue(set2, "autoupdate") == "Off",
          "iniSet replaces a key in place, preserving the rest");
    std::string set3 = iniSet("channel=Beta\nchannel=Beta\n", "channel", "Stable");
    check(set3 == "channel=Stable\n", "iniSet drops duplicate keys");

    // Zip extraction for the update helper (issue #29).
    zipTests();

    // Auto-update prompt gating.
    check(shouldPromptForUpdate(true, true, false, false), "prompt: staged + idle -> prompt");
    check(!shouldPromptForUpdate(false, true, false, false), "prompt: setting off -> no prompt");
    check(!shouldPromptForUpdate(true, false, false, false), "prompt: nothing staged -> no prompt");
    check(!shouldPromptForUpdate(true, true, true, false), "prompt: dismissed -> no prompt");
    check(!shouldPromptForUpdate(true, true, false, true),
          "prompt: analysis running -> prompt waits");

    std::cout << (g_failures == 0 ? "ALL PASS" : "FAILURES") << ": " << g_passes
              << " passed, " << g_failures << " failed\n";
    return g_failures == 0 ? 0 : 1;
}
