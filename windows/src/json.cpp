#include "json.h"

#include <cctype>

namespace wordshelper {
namespace {

struct Parser {
    const std::string& s;
    size_t pos = 0;
    std::string error;

    explicit Parser(const std::string& text) : s(text) {}

    void skipWs() {
        while (pos < s.size() && std::isspace(static_cast<unsigned char>(s[pos]))) ++pos;
    }
    bool fail(const std::string& msg) {
        if (error.empty()) error = msg + " at offset " + std::to_string(pos);
        return false;
    }
    JsonValue parseValue() {
        skipWs();
        JsonValue v;
        if (pos >= s.size()) { fail("unexpected end"); return v; }
        char c = s[pos];
        if (c == '{') return parseObject();
        if (c == '[') return parseArray();
        if (c == '"') { v.type = JsonValue::Type::String; v.str = parseStringRaw(); return v; }
        if (c == 't') { expectLit("true"); v.type = JsonValue::Type::Bool; v.boolean = true; return v; }
        if (c == 'f') { expectLit("false"); v.type = JsonValue::Type::Bool; v.boolean = false; return v; }
        if (c == 'n') { expectLit("null"); return v; }
        return parseNumber();
    }
    void expectLit(const char* lit) {
        for (const char* p = lit; *p; ++p) {
            if (pos >= s.size() || s[pos] != *p) { fail("bad literal"); return; }
            ++pos;
        }
    }
    JsonValue parseNumber() {
        JsonValue v;
        size_t start = pos;
        if (pos < s.size() && (s[pos] == '-' || s[pos] == '+')) ++pos;
        while (pos < s.size() &&
               (std::isdigit(static_cast<unsigned char>(s[pos])) || s[pos] == '.' ||
                s[pos] == 'e' || s[pos] == 'E' || s[pos] == '-' || s[pos] == '+'))
            ++pos;
        try {
            v.number = std::stod(s.substr(start, pos - start));
            v.type = JsonValue::Type::Number;
        } catch (...) { fail("bad number"); }
        return v;
    }
    std::string parseStringRaw() {
        std::string out;
        if (pos >= s.size() || s[pos] != '"') { fail("expected string"); return out; }
        ++pos;
        while (pos < s.size() && s[pos] != '"') {
            char c = s[pos++];
            if (c == '\\' && pos < s.size()) {
                char e = s[pos++];
                switch (e) {
                    case 'n': out += '\n'; break;
                    case 't': out += '\t'; break;
                    case 'r': out += '\r'; break;
                    case 'b': out += '\b'; break;
                    case 'f': out += '\f'; break;
                    case '/': out += '/'; break;
                    case '\\': out += '\\'; break;
                    case '"': out += '"'; break;
                    case 'u': {
                        unsigned code = 0;
                        for (int i = 0; i < 4 && pos < s.size(); ++i) {
                            char h = s[pos++];
                            code <<= 4;
                            if (h >= '0' && h <= '9') code += static_cast<unsigned>(h - '0');
                            else if (h >= 'a' && h <= 'f') code += static_cast<unsigned>(h - 'a' + 10);
                            else if (h >= 'A' && h <= 'F') code += static_cast<unsigned>(h - 'A' + 10);
                        }
                        if (code < 0x80) {
                            out += static_cast<char>(code);
                        } else if (code < 0x800) {
                            out += static_cast<char>(0xC0 | (code >> 6));
                            out += static_cast<char>(0x80 | (code & 0x3F));
                        } else {
                            out += static_cast<char>(0xE0 | (code >> 12));
                            out += static_cast<char>(0x80 | ((code >> 6) & 0x3F));
                            out += static_cast<char>(0x80 | (code & 0x3F));
                        }
                        break;
                    }
                    default: out += e; break;
                }
            } else {
                out += c;
            }
        }
        if (pos < s.size()) ++pos; // closing quote
        return out;
    }
    JsonValue parseArray() {
        JsonValue v; v.type = JsonValue::Type::Array;
        ++pos; skipWs();
        if (pos < s.size() && s[pos] == ']') { ++pos; return v; }
        while (true) {
            v.array.push_back(parseValue());
            skipWs();
            if (pos < s.size() && s[pos] == ',') { ++pos; continue; }
            if (pos < s.size() && s[pos] == ']') { ++pos; break; }
            fail("expected ',' or ']'"); break;
        }
        return v;
    }
    JsonValue parseObject() {
        JsonValue v; v.type = JsonValue::Type::Object;
        ++pos; skipWs();
        if (pos < s.size() && s[pos] == '}') { ++pos; return v; }
        while (true) {
            skipWs();
            std::string key = parseStringRaw();
            skipWs();
            if (pos < s.size() && s[pos] == ':') ++pos; else fail("expected ':'");
            v.object[key] = parseValue();
            skipWs();
            if (pos < s.size() && s[pos] == ',') { ++pos; continue; }
            if (pos < s.size() && s[pos] == '}') { ++pos; break; }
            fail("expected ',' or '}'"); break;
        }
        return v;
    }
};

} // namespace

JsonValue parseJson(const std::string& text, std::string* error) {
    Parser p(text);
    JsonValue v = p.parseValue();
    if (error) *error = p.error;
    if (!p.error.empty()) return JsonValue{};
    return v;
}

} // namespace wordshelper
