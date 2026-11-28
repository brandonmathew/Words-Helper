#pragma once
#include <string>

namespace wordshelper {

enum class Channel { Stable, Beta };

std::string channelName(Channel c);
Channel channelFromName(const std::string& name); // defaults to Beta

// Semver comparison including prerelease ordering: a prerelease sorts
// before the same release (1.0.0-beta.1 < 1.0.0), and dot-separated
// prerelease identifiers compare numerically when both are numeric
// (beta.2 < beta.10). Returns -1, 0, or 1.
int compareVersions(const std::string& a, const std::string& b);

// Result of one update check.
struct UpdateInfo {
    bool ok = false;          // the check itself completed
    bool updateAvailable = false;
    std::string latestVersion; // tag without leading 'v'
    std::string assetName;
    std::string assetUrl;
    std::string sha256Url;     // URL of the matching .sha256 asset
    std::string error;         // set when ok == false
};

// Pure selection logic over a GitHub releases JSON document (the body of
// GET /repos/brandonmathew/Words-Helper/releases). Picks the newest
// release for the channel, then the asset whose name matches
// WordsHelper-*.zip (excluding .sha256 sidecars), plus its .sha256 asset.
// currentVersion is compared with compareVersions; an update is available
// only when the picked version is strictly newer.
UpdateInfo selectUpdate(const std::string& releasesJson, Channel channel,
                        const std::string& currentVersion);

// Loads/saves the update channel in a small config file that lives next
// to the executable (WordsHelper.ini, key channel=Stable|Beta).
Channel loadChannel();
void saveChannel(Channel c);

// Performs the full check over HTTPS (WinHTTP, Windows only). On other
// platforms returns ok=false with an explanatory error.
UpdateInfo checkForUpdates(Channel channel, const std::string& currentVersion);

// Downloads the update, verifies its SHA-256 against the .sha256 asset,
// launches WordsHelperUpdater next to the main exe, and (on success)
// returns true; the caller should then exit so the helper can replace
// files. Windows only.
bool downloadAndApply(const UpdateInfo& info, std::string& error);

} // namespace wordshelper
