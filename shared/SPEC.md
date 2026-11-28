# Words Helper — Solver Spec v1

Both solver cores (Kotlin in `android/core`, C++ in `windows/`) implement this
spec exactly, so they return identical moves for identical inputs. The
algorithm (anchors, cross-checks, extend across/down) is loosely based on the
WordsWithFriendsHelper project by Elijah Sawyers (MIT) — see
`shared/ATTRIBUTION.md`. This is a fresh implementation written from the
algorithm description.

## Inputs

A problem is a JSON object (see `vectors.json` for examples):

| Field | Meaning |
|---|---|
| `size` | Board dimension N. The board is N×N. Never assumed; always supplied. |
| `bonuses` | List of `{row, col, type}` for premium cells, `type` one of `DL`, `TL`, `DW`, `TW`. Cells not listed have no bonus. Bonuses only apply to tiles placed this move. |
| `start` | `[row, col]` of the start cell. On an empty board a legal move must cover it. |
| `letterValues` | Map of letter → points, including `"?"` (blank) = 0. |
| `bingoBonus` | Points added when a move places `bingoTiles` rack tiles. |
| `bingoTiles` | Number of newly placed tiles that earns the bingo (normally 7). |
| `board` | N strings of length N. `.` = empty; `A`–`Z` = a tile; `?` = a blank tile already on the board (worth 0). |
| `rack` | The player's tiles as a string, e.g. `"KOUDTIA"`. `?` is a blank wildcard that may stand for any letter and scores 0. |
| `dictionary` | List of words (uppercase). Every word a move forms must be in it. |

Coordinates are 0-based `[row, col]`, row 0 at the top.

## Output

The single best move, or `null` when no legal move exists:

```json
{ "word": "CATS", "score": 14, "direction": "across",
  "start": [2, 1], "end": [2, 4] }
```

`word` is the full main word including letters already on the board.
`start`/`end` are the first/last cells of the main word.

## Legality

1. A move places 1–`len(rack)` rack tiles on empty cells, all in one row
   (across) or one column (down), forming one contiguous main word of
   length ≥ 2 including any board letters in the span.
2. On an empty board the main word must cover `start`. Otherwise the move
   must connect: it covers at least one board letter, or places a tile
   orthogonally adjacent to a board letter (equivalently, it uses an anchor
   or extends an existing word).
3. Every cross word (perpendicular contiguous run of length ≥ 2 through a
   newly placed tile) must be in the dictionary. The main word must be in
   the dictionary.
4. A one-tile move whose main word has length 1 is not generated (matches
   the reference algorithm); a single tile is playable only as part of a
   main word of length ≥ 2 or where the perpendicular run is the main word.

## Generation (anchors + cross-checks + extend)

- **Anchors**: empty cells orthogonally adjacent to an occupied cell. On an
  empty board, `start` is the only anchor.
- **Cross-checks**: for each empty cell and each play direction, the set of
  letters whose perpendicular run (letters above/below, or left/right,
  plus the candidate) is either length 1 (no perpendicular neighbours) or a
  dictionary word.
- **Extend**: from each anchor, build words rightward/downward, optionally
  preceded by a left/top part built from rack tiles ending at the anchor,
  recursing over rack tiles that pass the cross-check for their cell and
  over board letters already in the span. Every dictionary word reaching a
  cell where the next cell is empty or off-board is a candidate.

Implementations may use any internal search order **provided the candidate
set and the tie-breaking below produce the specified result**.

## Scoring

- Main word: sum over its letters — board letters count face value
  (blank `?` = 0); newly placed tiles count `letterValue × letterMultiplier`
  (DL = 2, TL = 3) — then multiply the sum by the word multipliers of the
  newly placed tiles' cells (DW = 2, TW = 3, stacking multiplicatively).
- Each cross word of length ≥ 2 through a newly placed tile scores the same
  way (the new tile's letter/word multipliers apply to that cross word).
- Bingo: if the number of newly placed tiles equals `bingoTiles`, add
  `bingoBonus` once.
- Tiles played from a blank (`?` in the rack) score 0 regardless of the
  letter they stand for, but their cell's word multiplier still applies.

## Tie-breaking (both cores must agree exactly)

Order candidates by:

1. score, descending
2. direction: `across` before `down`
3. word, ascending (lexicographic, A–Z)
4. start row, ascending
5. start col, ascending

The first candidate in this order is the answer.

## Test vectors

`vectors.json` contains:

- **Synthetic cases** with tiny dictionaries and an `expected` move (or
  `null`) that is hand-verifiable from this spec.
- **Real-board fixtures** (transcriptions of real games; bonus maps
  transcribed from screenshots, to be re-verified against detection in
  Stage 2). These have `expected: null` and `"assertLegalityAndAgreement":
  true`: tests must verify with an independent checker (not the solver's
  own scoring code) that the returned move is legal and correctly scored,
  and that the Kotlin and C++ cores return exactly the same move.
