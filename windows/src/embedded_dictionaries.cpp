// Embedded per-game dictionaries: the word lists live in the
// executable (see embedded_dictionaries.h and issue #29).
#include "embedded_dictionaries.h"

#include "embedded_dictionary_data.h"

namespace wordshelper {

std::string_view embeddedScrabbleText() {
    return {embedded_dict::kEmbeddedScrabbleDict, embedded_dict::kEmbeddedScrabbleDictSize};
}

std::string_view embeddedWwfText() {
    return {embedded_dict::kEmbeddedWwfDict, embedded_dict::kEmbeddedWwfDictSize};
}

DictionarySet loadEmbeddedDictionaries() {
    DictionarySet set;
    std::string error;
    // Parse into fresh vectors so a (never expected) parse failure
    // leaves the corresponding list empty rather than half-filled.
    std::vector<std::string> words;
    if (parseDictionaryText(std::string(embeddedScrabbleText()), words, error))
        set.scrabble = std::move(words);
    words.clear();
    if (parseDictionaryText(std::string(embeddedWwfText()), words, error))
        set.wwf = std::move(words);
    return set;
}

} // namespace wordshelper
