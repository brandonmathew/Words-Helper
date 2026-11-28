# Words With Friends list — provenance and licensing

`wwf.txt` in this directory is the word list the app uses for the
Words With Friends profile, compiled into `WordsHelper.exe`
(generated data: `windows/include/embedded_dictionary_data.h`).

## What it is

The word list Words With Friends itself validates against, as
extracted from the game. Zynga has never published the list; its
support pages say only that the English list contains "more than
173,000 acceptable words", that it grew out of the public-domain
ENABLE lexicon, and that Zynga has edited it ever since (their rule
book names ZEN and TEXTING as Zynga additions — both are present in
this file).

This copy is the lexicon for **Words With Friends 5.90**, extracted
from the game and maintained for years as the Words With Friends
lexicon in Zyzzyva (the Scrabble/WWF word-study program). It contains
**173,098 words**.

Cross-check: an independent community copy of the extracted list
(gonsie/wwfred `masterlist.txt`) agrees with this file on 173,097 of
its 173,098 words.

## Source

- Repository: https://github.com/scrabblewords/scrabblewords — the
  public lexicon-data set shipped with NASPA Zyzzyva.
- File: `words/North-American/WWF.txt`, at commit
  `aa81e5b76f6a2edf964676b71ee8c1213c41f507` (2013-05-23, "Update WWF
  lexicon for Words With Friends 5.90", Michael Thelen).
- SHA-256 of that source file:
  `359bd2cab10f7010229c5ef019200d36596010ee04869c9bb1994630d8d878d6`

## What was changed

The source file groups words by length; `wwf.txt` holds exactly the
same set of words, re-sorted alphabetically, one word per line, LF
endings. Every line was verified to be plain A–Z; no words were added,
removed, or edited.

- SHA-256 of the shipped `wwf.txt`:
  `0ae92c2b25cb774620de1bb822579dcb40e7e2e5db8b93363d780c13272caf25`

## Honest limits

- The extraction is from 2013 (game version 5.90). Zynga adds and
  removes words quietly between app updates and publishes no change
  log, so this list **may lag the game's current dictionary**: a
  small number of words Zynga has added since (for example newer
  coinages such as EMOJI or SELFIE) will be missed, and a small
  number it has removed may still be suggested. It is by far the
  closest available match — Zynga's own stated size ("more than
  173,000") matches this file's 173,098 words — but it is not
  guaranteed identical to what the game accepts today.
- The underlying list is Zynga's work product built on the
  public-domain ENABLE lexicon. It is bundled here for personal,
  non-commercial use of this app; its presence here is not a licence
  to redistribute it or use it commercially.
