#include "updater.h"

#include "json.h"
#include "sha256.h"
#include "version.h"

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <ctime>
#include <fstream>
#include <sstream>

#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#include <winhttp.h>
#pragma comment(lib, "winhttp.lib")
#endif

namespace wordshelper {

std::string channelName(Channel c) { return c == Channel::Stable ? "Stable" : "Beta"; }

Channel channelFromName(const std::string& name) {
    return name == "Stable" ? Channel::Stable : Channel::Beta;
}

namespace {

struct SemVer {
    long core[3] = {0, 0, 0};
    std::vector<std::string> pre; // empty = release
    bool hasPre = false;
};

SemVer parseVersion(std::string v) {
    SemVer out;
    if (!v.empty() && (v[0] == 'v' || v[0] == 'V')) v = v.substr(1);
    auto plus = v.find('+');
    if (plus != std::string::npos) v = v.substr(0, plus);
    auto dash = v.find('-');
    std::string core = (dash == std::string::npos) ? v : v.substr(0, dash);
    if (dash != std::string::npos) {
        out.hasPre = true;
        std::string rest = v.substr(dash + 1);
        size_t at = 0;
        while (true) {
            auto dot = rest.find('.', at);
            out.pre.push_back(rest.substr(at, dot == std::string::npos ? dot : dot - at));
            if (dot == std::string::npos) break;
            at = dot + 1;
        }
    }
    size_t at = 0;
    for (int i = 0; i < 3; ++i) {
        auto dot = core.find('.', at);
        std::string part = core.substr(at, dot == std::string::npos ? dot : dot - at);
        out.core[i] = part.empty() ? 0 : std::strtol(part.c_str(), nullptr, 10);
        if (dot == std::string::npos) break;
        at = dot + 1;
    }
    return out;
}

bool isNumeric(const std::string& s) {
    return !s.empty() && std::all_of(s.begin(), s.end(),
                                     [](unsigned char ch) { return std::isdigit(ch); });
}

std::string exeDir() {
#ifdef _WIN32
    char buf[MAX_PATH];
    DWORD n = GetModuleFileNameA(nullptr, buf, MAX_PATH);
    if (n == 0) return ".";
    std::string path(buf, n);
    auto slash = path.find_last_of("\\/");
    return slash == std::string::npos ? "." : path.substr(0, slash);
#else
    return ".";
#endif
}

std::string configPath() { return exeDir() + "/WordsHelper.ini"; }

} // namespace

int compareVersions(const std::string& a, const std::string& b) {
    SemVer va = parseVersion(a), vb = parseVersion(b);
    for (int i = 0; i < 3; ++i) {
        if (va.core[i] != vb.core[i]) return va.core[i] < vb.core[i] ? -1 : 1;
    }
    if (!va.hasPre && !vb.hasPre) return 0;
    if (!va.hasPre) return 1;  // release > prerelease
    if (!vb.hasPre) return -1;
    size_t n = std::min(va.pre.size(), vb.pre.size());
    for (size_t i = 0; i < n; ++i) {
        const std::string& x = va.pre[i];
        const std::string& y = vb.pre[i];
        if (x == y) continue;
        if (isNumeric(x) && isNumeric(y)) {
            long xi = std::strtol(x.c_str(), nullptr, 10);
            long yi = std::strtol(y.c_str(), nullptr, 10);
            if (xi != yi) return xi < yi ? -1 : 1;
            continue;
        }
        if (isNumeric(x)) return -1; // numeric < alphanumeric (semver)
        if (isNumeric(y)) return 1;
        return x < y ? -1 : 1;
    }
    if (va.pre.size() == vb.pre.size()) return 0;
    return va.pre.size() < vb.pre.size() ? -1 : 1;
}

UpdateInfo selectUpdate(const std::string& releasesJson, Channel channel,
                        const std::string& currentVersion) {
    UpdateInfo info;
    std::string err;
    JsonValue root = parseJson(releasesJson, &err);
    if (!err.empty()) {
        info.error = "could not parse releases response (" + err + ")";
        return info;
    }
    if (root.type != JsonValue::Type::Array) {
        // GitHub error responses (rate limit, abuse detection, ...) are
        // JSON objects with a "message" field. They parse fine but are
        // not a release list; surface GitHub's own wording instead of
        // misreporting them as a parse failure.
        if (root.type == JsonValue::Type::Object) {
            const JsonValue* msg = root.find("message");
            if (msg && msg->type == JsonValue::Type::String && !msg->str.empty()) {
                info.error = "GitHub reported: " + msg->str;
                return info;
            }
        }
        info.error = "unexpected releases response from GitHub (not a list)";
        return info;
    }
    const JsonValue* best = nullptr;
    std::string bestVersion;
    for (const JsonValue& rel : root.array) {
        const JsonValue* draft = rel.find("draft");
        if (draft && draft->boolean) continue;
        const JsonValue* pre = rel.find("prerelease");
        bool isPre = pre && pre->boolean;
        if (channel == Channel::Stable && isPre) continue;
        const JsonValue* tag = rel.find("tag_name");
        if (!tag) continue;
        std::string ver = tag->asString();
        if (!ver.empty() && ver[0] == 'v') ver = ver.substr(1);
        if (best == nullptr || compareVersions(ver, bestVersion) > 0) {
            best = &rel;
            bestVersion = ver;
        }
    }
    if (best == nullptr) {
        info.ok = true; // check completed; nothing for this channel
        return info;
    }
    info.ok = true;
    info.latestVersion = bestVersion;
    if (compareVersions(bestVersion, currentVersion) <= 0) return info;

    const JsonValue* assets = best->find("assets");
    if (assets && assets->type == JsonValue::Type::Array) {
        for (const JsonValue& a : assets->array) {
            const JsonValue* nm = a.find("name");
            const JsonValue* url = a.find("browser_download_url");
            if (!nm || !url) continue;
            std::string name = nm->asString();
            bool isZip = name.size() > 4 && name.compare(name.size() - 4, 4, ".zip") == 0;
            bool isSidecar = name.size() > 11 &&
                             name.compare(name.size() - 11, 11, ".zip.sha256") == 0;
            if (name.rfind("WordsHelper-", 0) == 0 && isZip && !isSidecar) {
                info.assetName = name;
                info.assetUrl = url->asString();
            }
        }
        if (!info.assetName.empty()) {
            std::string want = info.assetName + ".sha256";
            for (const JsonValue& a : assets->array) {
                const JsonValue* nm = a.find("name");
                const JsonValue* url = a.find("browser_download_url");
                if (nm && url && nm->asString() == want) info.sha256Url = url->asString();
            }
        }
    }
    info.updateAvailable = !info.assetName.empty();
    if (!info.updateAvailable) info.error = "newer release has no WordsHelper-*.zip asset";
    return info;
}

UpdateInfo interpretReleasesResponse(const std::string& body, int httpStatus,
                                     Channel channel,
                                     const std::string& currentVersion) {
    if (httpStatus == 200) return selectUpdate(body, channel, currentVersion);
    // Non-200: prefer GitHub's own error message when the body carries
    // one (the rate-limit body does); otherwise name the status code.
    // Either way the failure is reported as what it is, never as a
    // generic parse error.
    std::string err;
    JsonValue root = parseJson(body, &err);
    if (err.empty() && root.type == JsonValue::Type::Object) {
        const JsonValue* msg = root.find("message");
        if (msg && msg->type == JsonValue::Type::String && !msg->str.empty()) {
            UpdateInfo info;
            info.error = "GitHub reported (HTTP " + std::to_string(httpStatus) +
                         "): " + msg->str;
            return info;
        }
    }
    UpdateInfo info;
    info.error = "GitHub returned HTTP " + std::to_string(httpStatus) +
                 " for the update check";
    return info;
}

std::vector<std::string> parseReleaseTagsFromAtom(const std::string& atomXml) {
    std::vector<std::string> tags;
    const std::string marker = "/releases/tag/";
    size_t at = 0;
    while ((at = atomXml.find(marker, at)) != std::string::npos) {
        size_t start = at + marker.size();
        size_t end = start;
        while (end < atomXml.size()) {
            char c = atomXml[end];
            if (std::isalnum(static_cast<unsigned char>(c)) || c == '.' || c == '-' ||
                c == '_' || c == '+')
                ++end;
            else
                break;
        }
        if (end > start) {
            std::string tag = atomXml.substr(start, end - start);
            if (std::find(tags.begin(), tags.end(), tag) == tags.end())
                tags.push_back(tag);
        }
        at = end > start ? end : start;
    }
    return tags;
}

UpdateInfo selectUpdateFromTags(const std::vector<std::string>& tags,
                                Channel channel,
                                const std::string& currentVersion) {
    UpdateInfo info;
    info.ok = true; // the fallback check itself completed
    std::string bestVersion;
    for (const std::string& tag : tags) {
        std::string ver = tag;
        if (!ver.empty() && (ver[0] == 'v' || ver[0] == 'V')) ver = ver.substr(1);
        if (ver.empty()) continue;
        // The Atom feed carries no prerelease flag; derive it from the
        // tag's semver prerelease suffix, which matches how this repo
        // tags betas (v<version>-beta.N) versus stable releases.
        if (channel == Channel::Stable && parseVersion(ver).hasPre) continue;
        if (bestVersion.empty() || compareVersions(ver, bestVersion) > 0)
            bestVersion = ver;
    }
    if (bestVersion.empty()) return info;
    info.latestVersion = bestVersion;
    if (compareVersions(bestVersion, currentVersion) <= 0) return info;
    info.assetName = "WordsHelper-" + bestVersion + ".zip";
    info.assetUrl = "https://github.com/brandonmathew/Words-Helper/releases/download/v" +
                    bestVersion + "/" + info.assetName;
    info.sha256Url = info.assetUrl + ".sha256";
    info.updateAvailable = true;
    return info;
}

std::string iniValue(const std::string& contents, const std::string& key) {
    std::string prefix = key + "=";
    std::istringstream in(contents);
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.rfind(prefix, 0) == 0) return line.substr(prefix.size());
    }
    return "";
}

std::string iniSet(const std::string& contents, const std::string& key,
                   const std::string& value) {
    std::string prefix = key + "=";
    std::istringstream in(contents);
    std::ostringstream out;
    std::string line;
    bool written = false;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.rfind(prefix, 0) == 0) {
            if (!written) {
                out << prefix << value << "\n";
                written = true;
            }
            continue; // drop duplicate keys
        }
        if (!line.empty()) out << line << "\n";
    }
    if (!written) out << prefix << value << "\n";
    return out.str();
}

namespace {

std::string readConfig() {
    std::ifstream in(configPath(), std::ios::binary);
    if (!in) return "";
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

void writeConfigKey(const std::string& key, const std::string& value) {
    std::string updated = iniSet(readConfig(), key, value);
    std::ofstream out(configPath(), std::ios::trunc | std::ios::binary);
    if (out) out << updated;
}

} // namespace

Channel loadChannel() {
    std::string v = iniValue(readConfig(), "channel");
    return v.empty() ? Channel::Beta : channelFromName(v);
}

void saveChannel(Channel c) { writeConfigKey("channel", channelName(c)); }

bool loadAutoUpdate() {
    std::string v = iniValue(readConfig(), "autoupdate");
    if (v.empty()) return true; // default on
    return v != "Off" && v != "off" && v != "0";
}

void saveAutoUpdate(bool on) { writeConfigKey("autoupdate", on ? "On" : "Off"); }

long long nowEpochSeconds() {
    return static_cast<long long>(std::time(nullptr));
}

bool autoCheckDue(long long lastCheckEpoch, long long nowEpoch) {
    if (lastCheckEpoch <= 0) return true;  // never checked
    if (nowEpoch <= lastCheckEpoch) return true; // clock moved back; don't get stuck
    return nowEpoch - lastCheckEpoch >= kAutoCheckMinIntervalSeconds;
}

long long loadLastCheckEpoch() {
    std::string v = iniValue(readConfig(), "lastcheck");
    if (v.empty()) return 0;
    try {
        return std::stoll(v);
    } catch (...) {
        return 0;
    }
}

void saveLastCheckEpoch(long long epoch) {
    writeConfigKey("lastcheck", std::to_string(epoch));
}

bool shouldPromptForUpdate(bool autoUpdateEnabled, bool updateStaged,
                           bool dismissedThisSession, bool analysisRunning) {
    return autoUpdateEnabled && updateStaged && !dismissedThisSession &&
           !analysisRunning;
}

#ifdef _WIN32
namespace {

bool httpGet(const std::string& url, std::vector<unsigned char>& out, int& statusCode,
             std::string& error) {
    statusCode = 0;
    // Split URL into host and path (https only).
    const std::string prefix = "https://";
    if (url.rfind(prefix, 0) != 0) { error = "only https URLs are supported"; return false; }
    std::string rest = url.substr(prefix.size());
    auto slash = rest.find('/');
    std::string host = (slash == std::string::npos) ? rest : rest.substr(0, slash);
    std::string path = (slash == std::string::npos) ? "/" : rest.substr(slash);
    std::wstring whost(host.begin(), host.end());
    std::wstring wpath(path.begin(), path.end());

    HINTERNET session = WinHttpOpen(L"WordsHelper",
                                    WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
                                    WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0);
    if (!session) { error = "WinHttpOpen failed"; return false; }
    HINTERNET conn = WinHttpConnect(session, whost.c_str(), INTERNET_DEFAULT_HTTPS_PORT, 0);
    if (!conn) { error = "WinHttpConnect failed"; WinHttpCloseHandle(session); return false; }
    HINTERNET req = WinHttpOpenRequest(conn, L"GET", wpath.c_str(), nullptr,
                                       WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES,
                                       WINHTTP_FLAG_SECURE);
    if (!req) { error = "WinHttpOpenRequest failed"; WinHttpCloseHandle(conn); WinHttpCloseHandle(session); return false; }
    const wchar_t* headers = L"Accept: application/vnd.github+json\r\nUser-Agent: WordsHelper\r\n";
    bool ok = WinHttpSendRequest(req, headers, static_cast<DWORD>(-1), WINHTTP_NO_REQUEST_DATA, 0, 0, 0) &&
              WinHttpReceiveResponse(req, nullptr);
    if (ok) {
        DWORD code = 0;
        DWORD codeLen = sizeof(code);
        if (WinHttpQueryHeaders(req,
                                WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                                WINHTTP_HEADER_NAME_BY_INDEX, &code, &codeLen,
                                WINHTTP_NO_HEADER_INDEX))
            statusCode = static_cast<int>(code);
    }
    if (ok) {
        DWORD avail = 0;
        while (WinHttpQueryDataAvailable(req, &avail) && avail > 0) {
            std::vector<unsigned char> buf(avail);
            DWORD read = 0;
            if (!WinHttpReadData(req, buf.data(), avail, &read)) { ok = false; break; }
            out.insert(out.end(), buf.begin(), buf.begin() + read);
            if (read == 0) break;
        }
    }
    if (!ok) error = "HTTPS request failed";
    WinHttpCloseHandle(req);
    WinHttpCloseHandle(conn);
    WinHttpCloseHandle(session);
    return ok;
}

} // namespace
#endif

UpdateInfo checkForUpdates(Channel channel, const std::string& currentVersion) {
#ifdef _WIN32
    // Every performed check (automatic or manual) records its time so
    // the automatic launch check can pace itself; see startAutoCheck.
    saveLastCheckEpoch(nowEpochSeconds());
    std::vector<unsigned char> body;
    std::string error;
    int status = 0;
    UpdateInfo info;
    if (httpGet("https://api.github.com/repos/brandonmathew/Words-Helper/releases",
                body, status, error)) {
        info = interpretReleasesResponse(std::string(body.begin(), body.end()),
                                         status, channel, currentVersion);
        if (info.ok) return info;
    } else {
        info.error = error;
    }
    // Fallback: the API did not produce a usable answer (an error
    // object, a non-200 status, or a transport failure). The releases
    // Atom feed is served from github.com rather than the API host, so
    // it stays reachable in exactly those cases — notably the API's
    // unauthenticated rate limit. The feed result still goes through
    // the same SHA-256-verified download path as an API result.
    std::vector<unsigned char> feed;
    std::string feedError;
    int feedStatus = 0;
    if (httpGet("https://github.com/brandonmathew/Words-Helper/releases.atom",
                feed, feedStatus, feedError) &&
        feedStatus == 200) {
        UpdateInfo fallback = selectUpdateFromTags(
            parseReleaseTagsFromAtom(std::string(feed.begin(), feed.end())),
            channel, currentVersion);
        if (fallback.ok) return fallback;
    }
    return info; // the API's truthful error, as classified above
#else
    (void)channel; (void)currentVersion;
    UpdateInfo info;
    info.error = "update checks are only available in the Windows build";
    return info;
#endif
}

bool downloadUpdate(const UpdateInfo& info, std::string& stagedZipPath,
                    std::string& error) {
#ifdef _WIN32
    if (info.assetUrl.empty() || info.sha256Url.empty()) {
        error = "update is missing its download URL or .sha256 asset";
        return false;
    }
    std::vector<unsigned char> zip, shaBody;
    int zipStatus = 0, shaStatus = 0;
    if (!httpGet(info.assetUrl, zip, zipStatus, error)) return false;
    if (zipStatus != 200) {
        error = "download failed: GitHub returned HTTP " + std::to_string(zipStatus);
        return false;
    }
    if (!httpGet(info.sha256Url, shaBody, shaStatus, error)) return false;
    if (shaStatus != 200) {
        error = "download failed: GitHub returned HTTP " + std::to_string(shaStatus) +
                " for the checksum file";
        return false;
    }
    std::string shaText(shaBody.begin(), shaBody.end());
    std::istringstream iss(shaText);
    std::string expected;
    iss >> expected;
    std::string actual = sha256Hex(zip);
    if (expected.size() != 64 ||
        !std::equal(expected.begin(), expected.end(), actual.begin(),
                    [](char a, char b) {
                        return std::tolower(static_cast<unsigned char>(a)) ==
                               std::tolower(static_cast<unsigned char>(b));
                    })) {
        error = "SHA-256 verification failed; update discarded";
        return false;
    }
    std::string zipPath = exeDir() + "/WordsHelper-update.zip";
    {
        std::ofstream out(zipPath, std::ios::binary);
        if (!out) { error = "cannot write the downloaded update"; return false; }
        out.write(reinterpret_cast<const char*>(zip.data()),
                  static_cast<std::streamsize>(zip.size()));
    }
    stagedZipPath = zipPath;
    return true;
#else
    (void)info; (void)stagedZipPath;
    error = "updates are only available in the Windows build";
    return false;
#endif
}

bool applyStagedUpdate(const std::string& stagedZipPath, std::string& error) {
#ifdef _WIN32
    std::string dir = exeDir();
    char exeBuf[MAX_PATH];
    DWORD n = GetModuleFileNameA(nullptr, exeBuf, MAX_PATH);
    std::string exePath(exeBuf, n);
    std::string helper = dir + "/WordsHelperUpdater.exe";
    std::string cmd = "\"" + helper + "\" \"" + exePath + "\" \"" + stagedZipPath +
                      "\" \"" + dir + "\"";
    STARTUPINFOA si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    if (!CreateProcessA(nullptr, cmd.data(), nullptr, nullptr, FALSE, 0, nullptr,
                        dir.c_str(), &si, &pi)) {
        error = "could not launch WordsHelperUpdater";
        return false;
    }
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return true;
#else
    (void)stagedZipPath;
    error = "updates are only available in the Windows build";
    return false;
#endif
}

bool downloadAndApply(const UpdateInfo& info, std::string& error) {
    std::string stagedZipPath;
    if (!downloadUpdate(info, stagedZipPath, error)) return false;
    return applyStagedUpdate(stagedZipPath, error);
}

} // namespace wordshelper
