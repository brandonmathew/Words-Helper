// Maintainer tool for classifier training (see
// windows/tools/train_classifier.py): runs the detector's own glyph
// front-end - contrast ink, largest component, 48x48 normalisation,
// exactly as readLetter does - over a directory of rendered tile-crop
// images and writes the resulting masks as a binary dataset.
//
// Input files:  <label>_<anything>.png   (label = 'A'..'Z')
// Output:       dataset.bin - repeated records of
//               { uint8 label; uint8 mask[48*48] (0/1) }
//               and a line per rejected file on stderr.
//
// Build (from the repo root):
//   g++ -std=c++17 -O2 -I windows/include -I windows/third_party \
//       windows/tools/glyph_frontend.cpp -o glyph_frontend
// This file includes detect.cpp so the training data is produced by
// the shipped front-end code itself, not a re-implementation.
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <vector>

#include "../src/detect.cpp"

using namespace wordshelper;

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: glyph_frontend <image-dir> <out.bin>\n");
        return 2;
    }
    std::FILE* out = std::fopen(argv[2], "wb");
    if (!out) {
        std::fprintf(stderr, "cannot open output %s\n", argv[2]);
        return 1;
    }
    int written = 0, rejected = 0;
    std::vector<std::filesystem::path> files;
    for (const auto& e : std::filesystem::directory_iterator(argv[1]))
        if (e.path().extension() == ".png") files.push_back(e.path());
    std::sort(files.begin(), files.end());
    for (const auto& path : files) {
        std::string name = path.filename().string();
        char label = name.empty() ? '?' : name[0];
        Image img;
        if (label < 'A' || label > 'Z' || !loadImage(path.string(), img)) {
            std::fprintf(stderr, "skip %s\n", name.c_str());
            ++rejected;
            continue;
        }
        FImage f;
        toFloat(img, f);
        Crop crop = cropRect(f, 0, 0, img.width, img.height);
        Mask ink = contrastInk(crop);
        std::vector<Component> comps = components(ink);
        if (comps.empty()) {
            std::fprintf(stderr, "no-ink %s\n", name.c_str());
            ++rejected;
            continue;
        }
        const Component* best = &comps[0];
        for (const Component& c : comps)
            if (c.area > best->area) best = &c;
        if (best->area < 0.02 * crop.w * crop.h) {
            std::fprintf(stderr, "too-small %s\n", name.c_str());
            ++rejected;
            continue;
        }
        Mask nm = normalizeGlyph(best->mask);
        std::fputc(label, out);
        for (int i = 0; i < 48 * 48; ++i) std::fputc(nm.a[i] ? 1 : 0, out);
        ++written;
    }
    std::fclose(out);
    std::printf("glyph_frontend: wrote %d, rejected %d\n", written, rejected);
    return 0;
}
