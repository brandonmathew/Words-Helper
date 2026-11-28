#pragma once
#include <string>

namespace wordshelper {

// Extracts a zip archive into destDir. Supports stored (method 0) and
// deflate (method 8) entries, which is what Compress-Archive and zip
// produce. Directories are created as needed. Entries with absolute
// paths or ".." components are rejected.
//
// One bad entry never aborts the archive: every entry is attempted,
// and the return value is false (with *error naming the failures) only
// if some entry could not be extracted at all. An entry whose target
// cannot be opened for writing — e.g. a running program image, which
// Windows locks — is handled by renaming the existing file aside to
// "<name>.old" and writing the new file in its place (renaming a
// running image is allowed); the caller clears the stale ".old" files
// on a later run, when the old process is gone.
bool extractZip(const std::string& zipPath, const std::string& destDir,
                std::string* error = nullptr);

} // namespace wordshelper
