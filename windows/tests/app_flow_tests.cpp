// App-flow tests (Stage 2 app integration, per-game dictionaries):
// run the exact detect -> profile -> solve path the Windows GUI calls
// (app_flow.cpp) over the synthetic fixtures, using the two real
// bundled per-game dictionaries (NASPA NWL2023 for Scrabble, the
// extracted list for Words With Friends).
//
// Checks: each bundled list loads with its exact published word count
// and passes a per-game membership spot-check set; dictionary
// selection follows the detected game (layout match first, then the
// size fallback, with unknown games falling back to Scrabble and
// flagged as assumed); a missing per-game list falls back to the
// other game's list and is flagged. Per fixture: analysis must locate
// the board; detected size, board letters and rack must match the
// ground truth; the dictionary used must be the fixture game's own;
// any returned move must verify with the independent checker against
// the same Problem the app built. Failure paths are covered too:
// missing file, board-less image, and no dictionaries.
//
//   app_flow_tests <fixtures-dir> <scrabble-dictionary> <wwf-dictionary>
#include <algorithm>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

#include "app_flow.h"
#include "checker.h"
#include "embedded_dictionaries.h"
#include "json.h"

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

bool has(const std::vector<std::string>& words, const std::string& w) {
    return std::find(words.begin(), words.end(), w) != words.end();
}

void checkMembership(const std::vector<std::string>& words, const char* listName,
                     const std::string& word, bool expected) {
    check(has(words, word) == expected,
          std::string(listName) + (expected ? " contains " : " rejects ") + word);
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 4) {
        std::cerr << "usage: app_flow_tests <fixtures-dir> <scrabble-dictionary> "
                     "<wwf-dictionary>\n";
        return 2;
    }
    // Absolute, so the embedded-dictionary checks can chdir into an
    // empty directory without losing the fixtures.
    std::filesystem::path dir = std::filesystem::absolute(argv[1]);

    // The bundled per-game dictionaries themselves.
    DictionarySet dicts;
    std::string dictError;
    check(loadDictionaryFile(argv[2], dicts.scrabble, dictError),
          "Scrabble dictionary loads");
    check(loadDictionaryFile(argv[3], dicts.wwf, dictError),
          "Words With Friends dictionary loads");
    check(dicts.scrabble.size() == 196601,
          "Scrabble dictionary is NWL2023 (196601 words, got " +
              std::to_string(dicts.scrabble.size()) + ")");
    check(dicts.wwf.size() == 173098,
          "WWF dictionary has 173098 words (got " +
              std::to_string(dicts.wwf.size()) + ")");

    // Validity spot-checks: words the games accept that ENABLE1
    // missed, and ENABLE1 words the games reject (see
    // shared/DICTIONARY.md for the full measured comparison).
    for (const char* w : {"QI", "ZA", "XI", "XU", "ZEN", "TEXTING", "DAUNT", "ZYZZYVA"}) {
        checkMembership(dicts.scrabble, "NWL2023", w, true);
        checkMembership(dicts.wwf, "WWF", w, true);
    }
    // Scrabble-only: NWL2023 has them, WWF famously rejects both.
    for (const char* w : {"OK", "EW", "ABDUCTEE"}) {
        checkMembership(dicts.scrabble, "NWL2023", w, true);
        checkMembership(dicts.wwf, "WWF", w, false);
    }
    // WWF-only: in the game's list, not in NWL2023.
    checkMembership(dicts.wwf, "WWF", "ABRAID", true);
    checkMembership(dicts.scrabble, "NWL2023", "ABRAID", false);
    // In ENABLE1 but rejected by both games.
    checkMembership(dicts.scrabble, "NWL2023", "ABO", false);
    checkMembership(dicts.wwf, "WWF", "ABO", false);

    // The embedded dictionaries (issue #29): the app runs on the lists
    // compiled into the executable, with NO dictionary files on disk.
    // Run these checks from an empty working directory to prove no
    // file is consulted, and pin the embedded data itself: exact word
    // counts and membership, equality with the canonical list files,
    // and a full fixture analysis solved from the embedded set.
    {
        std::filesystem::path emptyDir =
            std::filesystem::temp_directory_path() / "wordshelper-nodicts";
        std::filesystem::remove_all(emptyDir);
        std::filesystem::create_directories(emptyDir);
        std::filesystem::path prevCwd = std::filesystem::current_path();
        std::filesystem::current_path(emptyDir);
        check(std::filesystem::is_empty(emptyDir),
              "embedded checks run in an empty directory (no dictionary files)");

        DictionarySet embedded = loadEmbeddedDictionaries();
        check(embedded.scrabble.size() == 196601,
              "embedded Scrabble dictionary is NWL2023 (196601 words, got " +
                  std::to_string(embedded.scrabble.size()) + ")");
        check(embedded.wwf.size() == 173098,
              "embedded WWF dictionary has 173098 words (got " +
                  std::to_string(embedded.wwf.size()) + ")");
        for (const char* w : {"QI", "ZA", "ZEN", "TEXTING"}) {
            checkMembership(embedded.scrabble, "embedded NWL2023", w, true);
            checkMembership(embedded.wwf, "embedded WWF", w, true);
        }
        // OTAKU is Scrabble-only: NWL has it, WWF rejects it (the
        // beta.9 case the per-game selection exists for).
        checkMembership(embedded.scrabble, "embedded NWL2023", "OTAKU", true);
        checkMembership(embedded.wwf, "embedded WWF", "OTAKU", false);
        checkMembership(embedded.scrabble, "embedded NWL2023", "ABO", false);
        checkMembership(embedded.wwf, "embedded WWF", "ABO", false);
        check(embedded.scrabble == dicts.scrabble && embedded.wwf == dicts.wwf,
              "embedded dictionaries equal the canonical shared/dictionary lists");

        // A fixture solved end to end from the embedded set alone.
        Analysis a = analyzeFile((dir / "synth-wwf-11.png").string(), embedded);
        check(a.detection.ok && a.dictionaryId == "wwf" && !a.dictionaryFallback,
              "embedded set solves the WWF fixture with the WWF dictionary");
        if (a.move) {
            Problem p = problemFromDetection(a.detection, a.profile, embedded.wwf);
            std::string verr;
            check(verifyMove(p, *a.move, &verr),
                  "embedded-set move verifies (" + a.move->word + " " +
                      std::to_string(a.move->score) + ")");
        } else {
            check(false, "embedded set produced a move for the WWF fixture");
        }

        std::filesystem::current_path(prevCwd);
        std::filesystem::remove_all(emptyDir);
    }

    // Dictionary selection by detected game.
    {
        Detection det;
        det.ok = true;
        det.size = 15;
        det.fingerprintUsed = true;
        det.fingerprintName = "Standard Scrabble 15x15";
        GameProfile p = profileForDetection(det);
        check(p.dictionaryId == "scrabble" && !p.assumed,
              "layout-matched Scrabble board selects the Scrabble dictionary");
        check(&dictionaryForProfile(dicts, p) == &dicts.scrabble,
              "dictionaryForProfile returns the NWL2023 list for Scrabble");
    }
    {
        Detection det;
        det.ok = true;
        det.size = 11;
        det.fingerprintUsed = true;
        det.fingerprintName = "Words With Friends 11x11";
        GameProfile p = profileForDetection(det);
        check(p.dictionaryId == "wwf" && !p.assumed,
              "layout-matched WWF board selects the WWF dictionary");
        check(&dictionaryForProfile(dicts, p) == &dicts.wwf,
              "dictionaryForProfile returns the WWF list for Words With Friends");
    }
    {
        Detection det;
        det.ok = true;
        det.size = 15;
        GameProfile p = profileForDetection(det);
        check(p.dictionaryId == "scrabble" && p.assumed,
              "unmatched 15x15 board assumes Scrabble");
    }
    {
        Detection det;
        det.ok = true;
        det.size = 11;
        GameProfile p = profileForDetection(det);
        check(p.dictionaryId == "wwf" && p.assumed,
              "unmatched 11x11 board assumes Words With Friends");
    }
    {
        Detection det;
        det.ok = true;
        det.size = 13;
        GameProfile p = profileForDetection(det);
        check(p.dictionaryId == "scrabble" && p.assumed,
              "unknown board size falls back to Scrabble, flagged assumed");
    }

    // Failure paths.
    Analysis missing = analyzeFile((dir / "no-such-image.png").string(), dicts);
    check(missing.status == AnalysisStatus::ImageLoadFailed, "missing image -> ImageLoadFailed");
    Image blank;
    blank.width = 64; blank.height = 64;
    blank.rgb.assign(64 * 64 * 3, 0);
    Analysis noBoard = analyzeImage(blank, dicts);
    check(noBoard.status == AnalysisStatus::NoBoard, "board-less image -> NoBoard");

    // Missing per-game list: the other game's list is used, flagged.
    {
        Image img;
        check(loadImage((dir / "synth-wwf-11.png").string(), img),
              "fallback check image loads");
        DictionarySet partial;
        partial.scrabble = dicts.scrabble; // wwf list missing
        Analysis a = analyzeImage(img, partial);
        check(a.detection.ok && a.profile.dictionaryId == "wwf" &&
                  a.dictionaryFallback && a.dictionaryId == "scrabble",
              "missing WWF list falls back to the Scrabble list, flagged");
        DictionarySet none;
        Analysis noDict = analyzeImage(img, none);
        check(noDict.status == AnalysisStatus::NoDictionary && noDict.detection.ok,
              "no dictionaries at all -> NoDictionary with detection");
    }

    int fixtures = 0, movesFound = 0;
    for (const auto& e : std::filesystem::directory_iterator(dir)) {
        if (e.path().extension() != ".json") continue;
        ++fixtures;
        std::string err;
        JsonValue truth = parseJson(readFile(e.path()), &err);
        std::string id = truth.find("id")->asString();
        std::filesystem::path imgPath = e.path();
        imgPath.replace_extension(".png");

        Analysis a = analyzeFile(imgPath.string(), dicts);
        check(a.status != AnalysisStatus::ImageLoadFailed && a.status != AnalysisStatus::NoBoard,
              id + ": board located via app flow");
        if (!a.detection.ok) continue;
        check(a.detection.size == truth.find("size")->asInt(), id + ": size matches truth");
        bool boardOk = true;
        const JsonValue* board = truth.find("board");
        for (int r = 0; r < a.detection.size; ++r)
            if (a.detection.board[r] != board->array[r].asString()) boardOk = false;
        check(boardOk, id + ": board letters match truth");
        check(a.detection.rack == truth.find("rack")->asString(), id + ": rack matches truth");

        // The dictionary used must be the fixture game's own list.
        if (id == "synth-scrabble-15")
            check(a.dictionaryId == "scrabble" && !a.dictionaryFallback,
                  id + ": solved with the Scrabble dictionary");
        if (id == "synth-wwf-11")
            check(a.dictionaryId == "wwf" && !a.dictionaryFallback,
                  id + ": solved with the Words With Friends dictionary");

        if (a.move) {
            ++movesFound;
            const std::vector<std::string>& used =
                a.dictionaryId == "wwf" ? dicts.wwf : dicts.scrabble;
            Problem p = problemFromDetection(a.detection, a.profile, used);
            std::string verr;
            check(verifyMove(p, *a.move, &verr),
                  id + ": suggested move verifies (" + a.move->word + " " +
                      std::to_string(a.move->score) + (verr.empty() ? "" : ", " + verr) + ")");
        } else {
            check(a.status == AnalysisStatus::NoMove || a.status == AnalysisStatus::NoRack,
                  id + ": no move reported honestly (status " +
                      std::to_string(static_cast<int>(a.status)) + ")");
        }
    }
    check(fixtures > 0, "fixtures were found");
    check(movesFound > 0, "at least one fixture produced a suggested move");
    std::cout << "fixtures: " << fixtures << ", moves found: " << movesFound
              << ", passes: " << g_passes << ", failures: " << g_failures << "\n";
    return g_failures == 0 ? 0 : 1;
}
