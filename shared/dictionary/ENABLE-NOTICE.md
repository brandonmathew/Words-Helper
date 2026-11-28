# ENABLE1 word list — provenance and licence

`enable1.txt` in this directory is the **ENABLE** word list (Enhanced
North American Benchmark Lexicon), the standard public-domain lexicon for
word games.

- **Name:** ENABLE1 (`enable1.txt`)
- **Authors:** M. Cooper, with Alan Beale as a major contributor.
- **Source:** https://github.com/dolph/dictionary (file `enable1.txt`),
  downloaded 2026-11-28. The file is stored verbatim (lowercase, one word
  per line); the apps uppercase entries when loading.
- **SHA-256 of the stored file:**
  `3f16130220645692ed49c7134e24a18504c2ca55b3c012f7290e3e77c63b1a89`
  (172,823 words — matches the widely mirrored canonical copy.)
- **Licence: public domain.** From the ENABLE notice (as reproduced in
  the SCOWL copyright file):

  > The ENABLE master word list, WORD.LST, is herewith formally released
  > into the Public Domain. Anyone is free to use it or distribute it in
  > any manner they see fit. […] Please mention the source and credit us
  > as originators of the list.

  This notice is that credit.

## Known limitations

ENABLE is a fixed, older list. It is **not** identical to any current
game's validation dictionary: for example it does not contain QI or ZA,
which Words With Friends and modern Scrabble lists accept, and it may
contain a few words a given game rejects. Bundling per-game exact
dictionaries (Words With Friends vs Scrabble) is a Stage 5 refinement —
see `shared/DICTIONARY.md`. Until then this list is the app's single
bundled dictionary for both games, and suggested moves should be read
with that caveat.
