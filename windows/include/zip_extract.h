#pragma once
#include <string>

namespace wordshelper {

// Extracts a zip archive into destDir. Supports stored (method 0) and
// deflate (method 8) entries, which is what Compress-Archive and zip
// produce. Directories are created as needed. Entries with absolute
// paths or ".." components are rejected. Returns false and sets *error
// on failure.
bool extractZip(const std::string& zipPath, const std::string& destDir,
                std::string* error = nullptr);

} // namespace wordshelper
