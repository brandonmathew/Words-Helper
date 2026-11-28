// Updater decision-logic tests (Stage 3): version comparison, release
// selection per channel (newer / older / equal, drafts, asset pairing),
// the persisted-settings INI helpers, and the auto-update prompt
// gating. All pure logic — no network, no files.
//
//   updater_tests
#include <iostream>
#include <string>

#include "updater.h"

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
