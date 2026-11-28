// Test runner for the C++ solver core.
//  - Vectors with "expected": exact equality, including null.
//  - Vectors with "assertLegalityAndAgreement": the returned move is
//    verified by the independent checker (checker.cpp); null is a
//    failure for these real-board fixtures.
//  - Vector results are printed to stdout AND written to
//    vector-results.txt next to the executable, one line per vector:
//      <id> <word|NULL> <score> <direction> <startRow,startCol>
//    For a null move the line is: <id> NULL 0 - -
//  - Extra unit checks: SHA-256 known answers, semver ordering, and
//    update-asset selection.
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

#include "checker.h"
#include "json.h"
#include "sha256.h"
#include "solver.h"
#include "updater.h"

namespace {

using namespace wordshelper;

int g_failures = 0;
int g_passes = 0;

void check(bool ok, const std::string& what) {
    if (ok) { ++g_passes; std::cout << "PASS " << what << "\n"; }
    else { ++g_failures; std::cout << "FAIL " << what << "\n"; }
}

std::string readFile(const std::filesystem::path& path) {
    std::ifstream in(path, std::ios::binary);
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

// Search upward from dir for shared/vectors.json.
std::filesystem::path findVectors(std::filesystem::path dir) {
    for (int i = 0; i < 8; ++i) {
        auto cand = dir / "shared" / "vectors.json";
        if (std::filesystem::exists(cand)) return cand;
        auto cand2 = dir / "words-helper" / "shared" / "vectors.json";
        if (std::filesystem::exists(cand2)) return cand2;
        if (!dir.has_parent_path() || dir.parent_path() == dir) break;
        dir = dir.parent_path();
    }
    return {};
}

Problem problemFromJson(const JsonValue& v) {
    Problem p;
    p.size = v.find("size")->asInt();
    p.bonuses.assign(p.size, std::vector<Bonus>(p.size, Bonus::None));
    if (const JsonValue* b = v.find("bonuses")) {
        for (const JsonValue& e : b->array) {
            int r = e.find("row")->asInt(), c = e.find("col")->asInt();
            std::string t = e.find("type")->asString();
            Bonus bonus = Bonus::None;
            if (t == "DL") bonus = Bonus::DL;
            else if (t == "TL") bonus = Bonus::TL;
            else if (t == "DW") bonus = Bonus::DW;
            else if (t == "TW") bonus = Bonus::TW;
            p.bonuses[r][c] = bonus;
        }
    }
    const JsonValue* st = v.find("start");
    p.startRow = st->array[0].asInt();
    p.startCol = st->array[1].asInt();
    if (const JsonValue* lv = v.find("letterValues")) {
        for (auto& kv : lv->object) p.letterValues[kv.first.empty() ? '?' : kv.first[0]] = kv.second.asInt();
    }
    p.bingoBonus = v.find("bingoBonus")->asInt();
    p.bingoTiles = v.find("bingoTiles")->asInt();
    if (const JsonValue* bd = v.find("board"))
        for (const JsonValue& row : bd->array) p.board.push_back(row.asString());
    p.rack = v.find("rack")->asString();
    if (const JsonValue* d = v.find("dictionary"))
        for (const JsonValue& w : d->array) p.dictionary.push_back(w.asString());
    return p;
}

std::string resultLine(const std::string& id, const std::optional<Move>& m) {
    std::ostringstream ss;
    if (!m) {
        ss << id << " NULL 0 - -";
    } else {
        ss << id << " " << m->word << " " << m->score << " " << m->direction << " "
           << m->startRow << "," << m->startCol;
    }
    return ss.str();
}

void unitTests() {
    check(sha256Hex(std::string("")) ==
              "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
          "sha256 empty string");
    check(sha256Hex(std::string("abc")) ==
              "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
          "sha256 abc");
    check(sha256Hex(std::string("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")) ==
              "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
          "sha256 56-byte FIPS vector");

    check(compareVersions("1.0.0-beta.1", "1.0.0") < 0, "semver beta.1 < release");
    check(compareVersions("1.0.0-beta.2", "1.0.0-beta.10") < 0, "semver beta.2 < beta.10");
    check(compareVersions("1.0.1", "1.0.0") > 0, "semver patch ordering");
    check(compareVersions("v1.2.0", "1.2.0") == 0, "semver leading v ignored");
    check(compareVersions("1.0.0-beta.1", "1.0.0-beta.1") == 0, "semver equality");

    const std::string releases = R"JSON([
      {"tag_name":"v1.0.0","prerelease":false,"draft":false,"assets":[
        {"name":"WordsHelper-1.0.0.zip","browser_download_url":"https://example.invalid/stable.zip"},
        {"name":"WordsHelper-1.0.0.zip.sha256","browser_download_url":"https://example.invalid/stable.zip.sha256"}]},
      {"tag_name":"v1.1.0-beta.1","prerelease":true,"draft":false,"assets":[
        {"name":"WordsHelper-1.1.0-beta.1.zip","browser_download_url":"https://example.invalid/beta.zip"},
        {"name":"WordsHelper-1.1.0-beta.1.zip.sha256","browser_download_url":"https://example.invalid/beta.zip.sha256"}]}
    ])JSON";
    UpdateInfo beta = selectUpdate(releases, Channel::Beta, "1.0.0-beta.1");
    check(beta.ok && beta.updateAvailable && beta.latestVersion == "1.1.0-beta.1" &&
              beta.assetName == "WordsHelper-1.1.0-beta.1.zip" &&
              beta.sha256Url == "https://example.invalid/beta.zip.sha256",
          "selectUpdate Beta picks newest prerelease + sha256 asset");
    UpdateInfo stable = selectUpdate(releases, Channel::Stable, "0.9.0");
    check(stable.ok && stable.updateAvailable && stable.latestVersion == "1.0.0",
          "selectUpdate Stable skips prereleases");
    UpdateInfo none = selectUpdate(releases, Channel::Stable, "1.0.0");
    check(none.ok && !none.updateAvailable, "selectUpdate no update when current");
}

} // namespace

int main(int argc, char** argv) {
    std::filesystem::path vectorsPath;
    if (argc > 1) {
        vectorsPath = argv[1];
    } else {
        vectorsPath = findVectors(std::filesystem::current_path());
        if (vectorsPath.empty())
            vectorsPath = findVectors(std::filesystem::absolute(argv[0]).parent_path());
    }
    if (vectorsPath.empty() || !std::filesystem::exists(vectorsPath)) {
        std::cout << "FAIL could not locate shared/vectors.json\n";
        return 1;
    }
    std::cout << "Using vectors: " << vectorsPath << "\n";

    std::string err;
    JsonValue root = parseJson(readFile(vectorsPath), &err);
    if (!err.empty()) {
        std::cout << "FAIL vectors.json parse: " << err << "\n";
        return 1;
    }
    const JsonValue* vectors = root.find("vectors");
    if (!vectors) {
        std::cout << "FAIL vectors.json has no vectors array\n";
        return 1;
    }

    std::ostringstream results;
    for (const JsonValue& v : vectors->array) {
        std::string id = v.find("id")->asString();
        Problem p = problemFromJson(v);
        std::optional<Move> got = findBestMove(p);
        results << resultLine(id, got) << "\n";

        const JsonValue* assertFlag = v.find("assertLegalityAndAgreement");
        if (assertFlag && assertFlag->boolean) {
            if (!got) {
                check(false, id + ": expected a legal move for the fixture, solver returned null");
                continue;
            }
            std::string verr;
            bool ok = verifyMove(p, *got, &verr);
            check(ok, id + ": independent legality/scoring check" +
                          (ok ? "" : " (" + verr + ")"));
        } else {
            const JsonValue* exp = v.find("expected");
            if (!exp) { check(false, id + ": no expected field"); continue; }
            if (exp->isNull()) {
                check(!got.has_value(), id + ": expected null");
            } else if (!got) {
                check(false, id + ": expected a move, solver returned null");
            } else {
                bool ok = got->word == exp->find("word")->asString() &&
                          got->score == exp->find("score")->asInt() &&
                          got->direction == exp->find("direction")->asString() &&
                          got->startRow == exp->find("start")->array[0].asInt() &&
                          got->startCol == exp->find("start")->array[1].asInt() &&
                          got->endRow == exp->find("end")->array[0].asInt() &&
                          got->endCol == exp->find("end")->array[1].asInt();
                check(ok, id + ": exact expected move");
                if (ok) {
                    std::string verr;
                    bool vok = verifyMove(p, *got, &verr);
                    check(vok, id + ": independent checker agrees" +
                                   (vok ? "" : " (" + verr + ")"));
                }
            }
        }
    }

    std::cout << "--- vector-results ---\n" << results.str() << "--- end vector-results ---\n";
    auto outPath = std::filesystem::absolute(argv[0]).parent_path() / "vector-results.txt";
    {
        std::ofstream out(outPath);
        out << results.str();
    }
    std::cout << "Vector results written to " << outPath << "\n";

    unitTests();

    std::cout << "RESULT: " << g_passes << " passed, " << g_failures << " failed\n";
    return g_failures == 0 ? 0 : 1;
}
