#pragma once
#include <string>
#include <vector>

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

// Pure classification of one HTTP response from the releases API.
// A 200 response is interpreted exactly like selectUpdate. Any other
// status is a failure whose error names the status code — and, when the
// body is a GitHub error object, carries GitHub's own "message" text
// (e.g. the rate-limit wording) so different failures no longer collapse
// into one generic parse error.
UpdateInfo interpretReleasesResponse(const std::string& body, int httpStatus,
                                     Channel channel,
                                     const std::string& currentVersion);

// Extracts release tags ("v1.0.0-beta.10") from the repo's releases Atom
// feed, in feed order (newest first), duplicates removed. The feed is
// served from github.com rather than the API, so it is not subject to
// the API's unauthenticated rate limit; it is the update check's
// fallback when the API errors.
std::vector<std::string> parseReleaseTagsFromAtom(const std::string& atomXml);

// Pure selection over Atom-feed tags, used only by the fallback path.
// Prerelease-ness is derived from the tag's semver prerelease suffix,
// matching how this repo tags betas (v<version>-beta.N) versus stable
// releases (v<version>). The asset URLs are the deterministic
// releases/download ones; the downloaded zip still goes through the
// usual SHA-256 verification before anything is installed.
UpdateInfo selectUpdateFromTags(const std::vector<std::string>& tags,
                                Channel channel,
                                const std::string& currentVersion);

// Automatic-check pacing: at most one automatic update check per
// interval, persisted as a "lastcheck" epoch-seconds key in
// WordsHelper.ini. Manual checks always go through (and also record
// their time). nowEpochSeconds wraps the wall clock for the call sites.
constexpr long long kAutoCheckMinIntervalSeconds = 30 * 60;
long long nowEpochSeconds();
bool autoCheckDue(long long lastCheckEpoch, long long nowEpoch);
long long loadLastCheckEpoch();
void saveLastCheckEpoch(long long epoch);

// Loads/saves settings in a small config file that lives next to the
// executable (WordsHelper.ini). Keys: channel=Stable|Beta,
// autoupdate=On|Off, and lastcheck=<epoch seconds>. Saving one key
// preserves the others.
Channel loadChannel();
void saveChannel(Channel c);

// Auto-update setting (Stage 3): when on (the default), the app checks
// for updates by itself on launch and downloads any newer version in
// the background, then prompts to restart.
bool loadAutoUpdate();
void saveAutoUpdate(bool on);

// Pure INI helpers (the config file is a flat list of key=value lines).
// iniValue returns "" when the key is absent; iniSet returns the file
// contents with the key set, preserving other lines and their order.
std::string iniValue(const std::string& contents, const std::string& key);
std::string iniSet(const std::string& contents, const std::string& key,
                   const std::string& value);

// Stage 3 auto-update prompt gating: a staged (downloaded + verified)
// update may be shown to the user only when the auto-update setting is
// on, the user has not dismissed it this session, and no analysis is
// currently running (the prompt waits for the analysis to finish).
bool shouldPromptForUpdate(bool autoUpdateEnabled, bool updateStaged,
                           bool dismissedThisSession, bool analysisRunning);

// Downloads the update and verifies its SHA-256 against the .sha256
// asset, writing the verified zip next to the executable without
// applying it. On success stagedZipPath holds the zip's path.
// Windows only.
bool downloadUpdate(const UpdateInfo& info, std::string& stagedZipPath,
                    std::string& error);

// Launches WordsHelperUpdater to apply a previously staged update zip
// (see downloadUpdate); on success the caller should exit so the helper
// can replace files. Windows only.
bool applyStagedUpdate(const std::string& stagedZipPath, std::string& error);

// Performs the full check over HTTPS (WinHTTP, Windows only). On other
// platforms returns ok=false with an explanatory error.
UpdateInfo checkForUpdates(Channel channel, const std::string& currentVersion);

// Downloads the update, verifies its SHA-256 against the .sha256 asset,
// launches WordsHelperUpdater next to the main exe, and (on success)
// returns true; the caller should then exit so the helper can replace
// files. Windows only.
bool downloadAndApply(const UpdateInfo& info, std::string& error);

} // namespace wordshelper
