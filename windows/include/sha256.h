#pragma once
#include <string>
#include <vector>

namespace wordshelper {

// SHA-256 of a byte buffer, returned as lowercase hex (64 chars).
// Implementation written for this project following FIPS 180-4.
std::string sha256Hex(const std::vector<unsigned char>& data);
std::string sha256Hex(const std::string& data);

} // namespace wordshelper
