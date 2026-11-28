#pragma once
// Minimal JSON parser sufficient for shared/vectors.json and the GitHub
// releases API response shape. No external dependencies.
#include <cstdint>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace wordshelper {

struct JsonValue {
    enum class Type { Null, Bool, Number, String, Array, Object };
    Type type = Type::Null;
    bool boolean = false;
    double number = 0.0;
    std::string str;
    std::vector<JsonValue> array;
    std::map<std::string, JsonValue> object;

    bool isNull() const { return type == Type::Null; }
    const JsonValue* find(const std::string& key) const {
        if (type != Type::Object) return nullptr;
        auto it = object.find(key);
        return it == object.end() ? nullptr : &it->second;
    }
    int asInt(int fallback = 0) const {
        return type == Type::Number ? static_cast<int>(number) : fallback;
    }
    std::string asString(const std::string& fallback = "") const {
        return type == Type::String ? str : fallback;
    }
};

// Parses text; on error returns a Null value and (if given) sets *error.
JsonValue parseJson(const std::string& text, std::string* error = nullptr);

} // namespace wordshelper
