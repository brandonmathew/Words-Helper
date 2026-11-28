# NWL2023 — provenance and licensing

`nwl2023.txt` in this directory is the word list the app uses for the
Scrabble profile, compiled into `WordsHelper.exe` (generated data:
`windows/include/embedded_dictionary_data.h`).

## What it is

The **NASPA Word List, 2023 edition (NWL2023)** — the official lexicon
for tournament Scrabble in the United States and Canada, maintained by
the NASPA Games Dictionary Committee. It took effect on 2024-02-29 and
contains **196,601 words** (2–15 letters).

Why this list for the Scrabble profile: PlayScrabble's official help
(playscrabble.com) lists the dictionaries behind its English US word
validation as the NASPA Word List (the page names the 2020 edition;
NWL2023 is the current edition of that same list). The international
counterpart, Collins Scrabble Words (CSW), is **not** used: it governs
UK/international play, not the US validation Brandon plays against.
Edition caveat: NWL2023 added or re-added 4,744 words and deleted 38
versus NWL2020, so if PlayScrabble still validates against the 2020
edition anywhere, a handful of suggestions could differ at the margins.

## Source

- Repository: https://github.com/scrabblewords/scrabblewords — the
  public lexicon-data set shipped with NASPA Zyzzyva (NASPA's official
  word-study program).
- File: `words/North-American/NWL2023.txt`, at commit
  `acb2b3ee5168dde4c20be66298cb5a5a928164ef` (2024-03-06, "NASPA
  Zyzzyva 3.4.1").
- SHA-256 of that source file:
  `4c07fcde5442145fa0e6c32f228e80b466595e2c72a65a7e79ddc55bd069090e`

## What was changed

The source file carries a short definition after each word (it is the
Zyzzyva study file). `nwl2023.txt` keeps only the first token of each
line — the word itself — sorted alphabetically, one word per line, LF
endings. Nothing was added or removed: the result has exactly 196,601
unique words, matching NASPA's published count for NWL2023, and its
per-length distribution matches the published table (107 two-letter
words, 1,085 three-letter, 4,247 four-letter, 9,476 five-letter,
16,706 six-letter).

- SHA-256 of the shipped `nwl2023.txt`:
  `7ced912101628ad7f80a38553fa79a5e6c2a163dd871d7251ca4cef10b12b97f`

## Licensing — stated honestly

NWL2023 is a **copyrighted work of NASPA Games** (built on sources
including Merriam-Webster's OSPD). It is not public domain and it is
not openly licensed: NASPA distributes the list to its members and
offers developer licences separately. This copy was taken from the
public mirror above and is bundled for personal, non-commercial use
of this app. Do not treat its presence here as a licence to
redistribute it or to use it commercially.
