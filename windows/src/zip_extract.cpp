// Minimal zip extractor: stored + deflate entries, with an inflate
// implementation following RFC 1951. Written for this project; no
// external dependencies.
#include "zip_extract.h"

#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <vector>

namespace wordshelper {
namespace {

struct BitReader {
    const unsigned char* data;
    size_t size;
    size_t bytePos = 0;
    unsigned int bitBuf = 0;
    int bitCount = 0;
    bool fail = false;
    int bits(int n) {
        while (bitCount < n) {
            if (bytePos >= size) { fail = true; return 0; }
            bitBuf |= static_cast<unsigned int>(data[bytePos++]) << bitCount;
            bitCount += 8;
        }
        int v = static_cast<int>(bitBuf & ((1u << n) - 1u));
        bitBuf >>= n; bitCount -= n;
        return v;
    }
};

struct Huffman {
    // Canonical Huffman decoding via per-length counts + sorted symbols.
    std::vector<int> counts;   // index = code length
    std::vector<int> symbols;  // symbols sorted by (length, symbol)
    bool build(const std::vector<int>& lengths) {
        counts.assign(16, 0);
        for (int l : lengths) if (l > 0) counts[l]++;
        if (counts[0] == static_cast<int>(lengths.size())) return false; // empty
        std::vector<int> offs(16, 0);
        for (int i = 1; i < 16; ++i) offs[i] = offs[i - 1] + counts[i - 1];
        symbols.assign(lengths.size(), 0);
        for (size_t s = 0; s < lengths.size(); ++s)
            if (lengths[s] > 0) symbols[offs[lengths[s]]++] = static_cast<int>(s);
        return true;
    }
    int decode(BitReader& br) const {
        int code = 0, first = 0, index = 0;
        for (int len = 1; len < 16; ++len) {
            code |= br.bits(1);
            int count = counts[len];
            if (code - first < count) return symbols[index + (code - first)];
            index += count; first = (first + count) << 1; code <<= 1;
        }
        br.fail = true;
        return -1;
    }
};

bool inflateBlock(BitReader& br, const Huffman& lit, const Huffman& dist,
                  std::vector<unsigned char>& out) {
    static const int lenBase[] = {3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258};
    static const int lenExt[] = {0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0};
    static const int distBase[] = {1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577};
    static const int distExt[] = {0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13};
    while (true) {
        int sym = lit.decode(br);
        if (br.fail || sym < 0) return false;
        if (sym < 256) { out.push_back(static_cast<unsigned char>(sym)); continue; }
        if (sym == 256) return true;
        sym -= 257;
        if (sym >= 29) return false;
        int length = lenBase[sym] + br.bits(lenExt[sym]);
        int dsym = dist.decode(br);
        if (br.fail || dsym < 0 || dsym >= 30) return false;
        int distv = distBase[dsym] + br.bits(distExt[dsym]);
        if (distv > static_cast<int>(out.size())) return false;
        size_t from = out.size() - static_cast<size_t>(distv);
        for (int i = 0; i < length; ++i) out.push_back(out[from + static_cast<size_t>(i)]);
        if (br.fail) return false;
    }
}

bool inflate(const unsigned char* data, size_t size, std::vector<unsigned char>& out) {
    BitReader br{data, size};
    while (true) {
        int bfinal = br.bits(1);
        int btype = br.bits(2);
        if (br.fail) return false;
        if (btype == 0) {
            br.bitBuf = 0; br.bitCount = 0; // align to byte
            if (br.bytePos + 4 > size) return false;
            unsigned int len = data[br.bytePos] | (data[br.bytePos + 1] << 8);
            br.bytePos += 4;
            if (br.bytePos + len > size) return false;
            out.insert(out.end(), data + br.bytePos, data + br.bytePos + len);
            br.bytePos += len;
        } else if (btype == 1 || btype == 2) {
            Huffman lit, dist;
            if (btype == 1) {
                std::vector<int> litLen(288), distLen(32);
                for (int i = 0; i < 288; ++i) litLen[i] = (i < 144) ? 8 : (i < 256) ? 9 : (i < 280) ? 7 : 8;
                for (int i = 0; i < 32; ++i) distLen[i] = 5;
                if (!lit.build(litLen) || !dist.build(distLen)) return false;
            } else {
                int hlit = br.bits(5) + 257;
                int hdist = br.bits(5) + 1;
                int hclen = br.bits(4) + 4;
                static const int order[] = {16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15};
                std::vector<int> clen(19, 0);
                for (int i = 0; i < hclen; ++i) clen[order[i]] = br.bits(3);
                Huffman ch;
                if (!ch.build(clen)) return false;
                std::vector<int> lens;
                while (static_cast<int>(lens.size()) < hlit + hdist) {
                    int sym = ch.decode(br);
                    if (br.fail || sym < 0) return false;
                    if (sym < 16) lens.push_back(sym);
                    else if (sym == 16) {
                        if (lens.empty()) return false;
                        int prev = lens.back();
                        int rep = 3 + br.bits(2);
                        while (rep--) lens.push_back(prev);
                    } else if (sym == 17) {
                        int rep = 3 + br.bits(3);
                        while (rep--) lens.push_back(0);
                    } else {
                        int rep = 11 + br.bits(7);
                        while (rep--) lens.push_back(0);
                    }
                }
                if (static_cast<int>(lens.size()) != hlit + hdist) return false;
                std::vector<int> litLen(lens.begin(), lens.begin() + hlit);
                std::vector<int> distLen(lens.begin() + hlit, lens.end());
                if (!lit.build(litLen) || !dist.build(distLen)) return false;
            }
            if (!inflateBlock(br, lit, dist, out)) return false;
        } else {
            return false;
        }
        if (bfinal) break;
    }
    return !br.fail;
}

// Writes one extracted entry. If the target cannot be opened for
// writing — the classic case is a running program image, which Windows
// locks against write opens — the existing file is renamed aside to
// "<path>.old" (renaming a running image is allowed) and the write is
// retried in its place. Returns false and sets *error when the entry
// could not be written either way.
bool writeEntry(const std::filesystem::path& outPath,
                const std::vector<unsigned char>& content, std::string* error) {
    auto tryWrite = [&]() {
        std::ofstream out(outPath, std::ios::binary);
        if (!out) return false;
        out.write(reinterpret_cast<const char*>(content.data()),
                  static_cast<std::streamsize>(content.size()));
        return static_cast<bool>(out);
    };
    if (tryWrite()) return true;
    std::error_code ec;
    std::filesystem::path aside = outPath;
    aside += ".old";
    std::filesystem::remove(aside, ec); // clear any stale leftover first
    ec.clear();
    std::filesystem::rename(outPath, aside, ec);
    if (!ec && tryWrite()) return true;
    if (error) *error = "cannot write " + outPath.string();
    return false;
}

uint16_t rd16(const unsigned char* p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
uint32_t rd32(const unsigned char* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

} // namespace

bool extractZip(const std::string& zipPath, const std::string& destDir, std::string* error) {
    auto failWith = [&](const std::string& msg) {
        if (error) *error = msg;
        return false;
    };
    std::ifstream in(zipPath, std::ios::binary);
    if (!in) return failWith("cannot open zip file");
    std::vector<unsigned char> zip((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());

    std::error_code ec;
    std::filesystem::create_directories(destDir, ec);

    // Walk the central directory (authoritative sizes/offsets; local
    // headers alone may carry zero sizes when data descriptors are used).
    if (zip.size() < 22) return failWith("file too small to be a zip");
    size_t eocd = zip.size() - 22;
    while (true) {
        if (rd32(&zip[eocd]) == 0x06054b50u) break;
        if (eocd == 0) return failWith("end of central directory not found");
        --eocd;
    }
    uint32_t cdCount = rd16(&zip[eocd + 10]);
    size_t pos = rd32(&zip[eocd + 16]);
    bool any = false;
    // Per-entry failures are collected here, never fatal: one bad or
    // unwritable entry must not silently drop the entries after it
    // (issue #29 — the wordlists sat behind the updater's own locked
    // program image and never landed).
    std::string entryErrors;
    auto noteFailure = [&](const std::string& msg) {
        if (!entryErrors.empty()) entryErrors += "; ";
        entryErrors += msg;
    };
    for (uint32_t entry = 0; entry < cdCount; ++entry) {
        if (pos + 46 > zip.size() || rd32(&zip[pos]) != 0x02014b50u)
            return failWith("bad central directory entry");
        uint16_t method = rd16(&zip[pos + 10]);
        uint32_t compSize = rd32(&zip[pos + 20]);
        uint32_t rawSize = rd32(&zip[pos + 24]);
        uint16_t nameLen = rd16(&zip[pos + 28]);
        uint16_t extraLen = rd16(&zip[pos + 30]);
        uint16_t commentLen = rd16(&zip[pos + 32]);
        uint32_t localOff = rd32(&zip[pos + 42]);
        if (pos + 46 + nameLen > zip.size()) return failWith("truncated central directory");
        std::string name(reinterpret_cast<const char*>(&zip[pos + 46]), nameLen);
        pos += 46 + nameLen + extraLen + commentLen;
        if (localOff + 30 > zip.size() || rd32(&zip[localOff]) != 0x04034b50u) {
            noteFailure("bad local header for " + name);
            continue;
        }
        uint16_t lNameLen = rd16(&zip[localOff + 26]);
        uint16_t lExtraLen = rd16(&zip[localOff + 28]);
        size_t dataOff = localOff + 30 + lNameLen + lExtraLen;
        if (dataOff + compSize > zip.size()) {
            noteFailure("truncated zip entry " + name);
            continue;
        }
        const unsigned char* data = &zip[dataOff];
        any = true;

        // Normalise separators and reject unsafe paths.
        for (char& ch : name) if (ch == '\\') ch = '/';
        if (name.empty()) continue;
        if (name.front() == '/' || name.find("..") != std::string::npos ||
            (name.size() >= 2 && name[1] == ':')) {
            noteFailure("unsafe path in zip: " + name);
            continue;
        }
        std::filesystem::path outPath = std::filesystem::path(destDir) / name;
        if (name.back() == '/') {
            std::filesystem::create_directories(outPath, ec);
            continue;
        }
        std::vector<unsigned char> content;
        if (method == 0) {
            content.assign(data, data + compSize);
        } else if (method == 8) {
            if (!inflate(data, compSize, content)) {
                noteFailure("inflate failed for " + name);
                continue;
            }
        } else {
            noteFailure("unsupported compression method in zip");
            continue;
        }
        if (content.size() != rawSize) {
            noteFailure("size mismatch for " + name);
            continue;
        }
        std::filesystem::create_directories(outPath.parent_path(), ec);
        std::string writeError;
        if (!writeEntry(outPath, content, &writeError)) noteFailure(writeError);
    }
    if (!any) return failWith("no entries found (not a zip or empty)");
    if (!entryErrors.empty()) return failWith(entryErrors);
    return true;
}

} // namespace wordshelper
