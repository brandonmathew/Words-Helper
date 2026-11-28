// App-flow tests (Stage 2 app integration): run the exact detect ->
// profile -> solve path the Windows GUI calls (app_flow.cpp) over the
// synthetic fixtures, using the real bundled ENABLE1 dictionary.
//
// Per fixture: analysis must locate the board; detected size, board
// letters and rack must match the ground truth; any returned move must
// verify with the independent checker against the same Problem the app
// built. At least one fixture must produce a move. Failure paths are
// covered too: missing file, board-less image, and no dictionary.
//
//   app_flow_tests <fixtures-dir> <dictionary-file>
#include <algorithm>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>

#include "app_flow.h"
#include "checker.h"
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

} // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::cerr << "usage: app_flow_tests <fixtures-dir> <dictionary-file>\n";
        return 2;
    }
    std::filesystem::path dir = argv[1];
    std::string dictPath = argv[2];

    // The bundled dictionary itself.
    std::vector<std::string> dictionary;
    std::string dictError;
    check(loadDictionaryFile(dictPath, dictionary, dictError), "bundled dictionary loads");
    check(dictionary.size() > 100000, "bundled dictionary has >100k words");
    check(std::find(dictionary.begin(), dictionary.end(), "DAUNT") != dictionary.end(),
          "bundled dictionary contains DAUNT");
    check(std::find(dictionary.begin(), dictionary.end(), "ZYZZYVA") != dictionary.end(),
          "bundled dictionary contains ZYZZYVA");

    // Failure paths.
    Analysis missing = analyzeFile((dir / "no-such-image.png").string(), dictPath);
    check(missing.status == AnalysisStatus::ImageLoadFailed, "missing image -> ImageLoadFailed");
    Image blank;
    blank.width = 64; blank.height = 64;
    blank.rgb.assign(64 * 64 * 3, 0);
    Analysis noBoard = analyzeImage(blank, dictionary);
    check(noBoard.status == AnalysisStatus::NoBoard, "board-less image -> NoBoard");

    int fixtures = 0, movesFound = 0;
    for (const auto& e : std::filesystem::directory_iterator(dir)) {
        if (e.path().extension() != ".json") continue;
        ++fixtures;
        std::string err;
        JsonValue truth = parseJson(readFile(e.path()), &err);
        std::string id = truth.find("id")->asString();
        std::filesystem::path imgPath = e.path();
        imgPath.replace_extension(".png");

        Analysis a = analyzeFile(imgPath.string(), dictPath);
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

        // No dictionary: detection still returned, but no move.
        Analysis noDict = analyzeFile(imgPath.string(), "");
        check(noDict.status == AnalysisStatus::NoDictionary && noDict.detection.ok,
              id + ": empty dictionary path -> NoDictionary with detection");

        if (a.move) {
            ++movesFound;
            Problem p = problemFromDetection(a.detection, a.profile, dictionary);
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
