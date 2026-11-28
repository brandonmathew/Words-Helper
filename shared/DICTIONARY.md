# Dictionary note

The solver takes its dictionary as an input (see SPEC.md). Three kinds
of word lists exist in this repo:

1. **Tiny hand-built test lists** inside `vectors.json`. These exist
   only to test the solver cores against hand-verifiable expectations.
2. **The two per-game lists the app actually uses**, both stored in
   `shared/dictionary/` as the canonical sources. They are compiled
   into `WordsHelper.exe` itself (generated data:
   `windows/include/embedded_dictionary_data.h`, produced by
   `windows/tools/gen_dictionaries.py`), so the app needs no
   dictionary files on disk and every update automatically carries
   the lists. (Up to beta.9 they shipped as loose files in the
   release zip, but the auto-updater silently failed to deliver
   them — issue #29.) The app detects which game a board belongs to
   (the profile logic in the Windows app flow) and uses the matching
   list, and the result panel always names the dictionary that
   produced a suggestion, with its word count:
   - **Scrabble → `nwl2023.txt`**: the NASPA Word List 2023,
     196,601 words. PlayScrabble's official help names the NASPA
     Word List for English US validation; NWL2023 is the current
     edition of that list. Provenance and licensing:
     `shared/dictionary/NWL2023-NOTICE.md`.
   - **Words With Friends → `wwf.txt`**: the game's own lexicon as
     extracted from the app (Words With Friends 5.90), 173,098
     words. Zynga does not publish its list, and the extraction may
     lag the game's current dictionary. Provenance and honest
     limits: `shared/dictionary/WWF-NOTICE.md`.
   - If the game cannot be identified (no known layout matched), the
     app falls back to the Scrabble list and the result panel says
     the game was assumed.
3. **ENABLE1** (`shared/dictionary/enable1.txt`, public domain) is
   kept in the repo for history only. It was the bundled dictionary
   up to beta.8, but it is neither game's list — it is no longer
   shipped in the release zip and the app no longer loads it.

## How different the lists are (measured)

| | ENABLE1 | NWL2023 (Scrabble) | WWF |
| --- | ---: | ---: | ---: |
| Words | 172,823 | 196,601 | 173,098 |
| Words ENABLE1 has that the game rejects | — | 4,684 | 130 |
| Game words ENABLE1 misses | — | 28,462 | 405 |

The two game lists also differ from each other: 28,205 words are in
NWL2023 but not WWF, and 4,702 are in WWF but not NWL2023. Concrete
examples:

- **QI, ZA** — valid in both games; ENABLE1 lacks both.
- **OK, EW** — valid Scrabble (NWL2023); Words With Friends rejects
  both.
- **ZEN, TEXTING** — valid in both games (named by Zynga as its own
  additions to WWF); ENABLE1 lacks both.
- **ABO** — ENABLE1 suggests it; both games reject it.
