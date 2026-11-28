# Dictionary note

The solver takes its dictionary as an input (see SPEC.md). Two kinds of
word lists exist in this repo:

1. **Tiny hand-built test lists** inside `vectors.json`. These exist only
   to test the solver cores against hand-verifiable expectations.
2. **One real bundled dictionary:** ENABLE1 (public domain), stored at
   `shared/dictionary/enable1.txt` with its provenance and licence notice
   in `shared/dictionary/ENABLE-NOTICE.md`. The Windows app ships it in
   the release zip as `words.txt` next to the executables and loads it at
   runtime, so the moves it suggests are real words, not test data.

ENABLE1 is a general Scrabble-style lexicon, **not** either game's exact
validation list. Words With Friends and Scrabble use different word
lists, and ENABLE differs from both (for example it lacks QI and ZA).
Sourcing and bundling per-game exact dictionaries — with a licence/terms
check for each — remains a **Stage 5** task. Until then, no other full
word list is bundled, downloaded, or copied from any other project.
