#pragma once
#include "app_flow.h"

#include <string_view>

namespace wordshelper {

// The two per-game word lists are compiled into the executable (data:
// include/embedded_dictionary_data.h, generated from the canonical
// sources in shared/dictionary/ by tools/gen_dictionaries.py), so the
// app needs no dictionary files on disk and every update automatically
// carries the lists. Loading loose words-scrabble.txt / words-wwf.txt
// files was dropped in issue #29: the auto-updater silently failed to
// deliver them.

// Raw embedded text of each list (one word per line).
std::string_view embeddedScrabbleText();
std::string_view embeddedWwfText();

// Both bundled dictionaries, parsed with parseDictionaryText — the
// DictionarySet the app runs with. Parsing cannot fail on the shipped
// data (the app-flow tests pin the exact word counts and membership);
// a list that somehow parsed empty comes back empty, which the
// analysis layer already handles honestly.
DictionarySet loadEmbeddedDictionaries();

} // namespace wordshelper
