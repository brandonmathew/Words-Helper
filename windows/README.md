# Words Helper — Windows

Windows half: the C++ solver core (same contract as `shared/SPEC.md`),
a minimal Win32 front end, the self-update path, and — since Stage 2 —
offline board detection from a screenshot.

## Layout

- `src/solver.cpp` — solver core (anchors/cross-check equivalent result
  set by exhaustive placement search; scoring and tie-breaking exactly
  per `shared/SPEC.md`). No board size, bonus map, or bingo value is
  hard-coded.
- `src/json.cpp` — minimal JSON parser (vectors file, GitHub API).
- `src/sha256.cpp` — SHA-256 (FIPS 180-4) used to verify update zips.
- `src/zip_extract.cpp` — zip extraction for the update helper:
  stored and deflate entries, with an in-tree inflate implementation.
- `src/updater.cpp` — update logic: channel selection, semver compare,
  GitHub Releases check over WinHTTP, SHA-256 verification, handoff to
  the helper.
- `src/app_main.cpp` — `WordsHelper` Win32 GUI (Windows only): name,
  version, persisted Stable/Beta channel toggle (stored in
  `WordsHelper.ini` next to the exe), Start/Stop placeholders, Check
  for updates, and the screenshot test flow (below).
- `src/app_flow.cpp` — the detect → profile → solve path the GUI
  calls: picks the scoring profile from the detector's matched layout,
  builds the solver problem, and reports honest outcome states (no
  board / no dictionary / unreadable rack / no legal move). Shared with
  `tests/app_flow_tests.cpp`, which runs the same path in CI over the
  synthetic fixtures with the bundled dictionary.
- `src/updater_main.cpp` — `WordsHelperUpdater` helper: waits for the
  main process to exit, extracts the update zip over the install
  directory, and relaunches the main exe.
- `tests/` — `solver_tests` runner plus `checker.cpp`, an independent
  legality/scoring checker that does not share code with the solver.
  Results are printed to stdout and written to `vector-results.txt`
  next to the test executable, one line per vector:
  `<id> <word|NULL> <score> <direction> <startRow,startCol>`
  (a null move prints `<id> NULL 0 - -`).

## Board detection (Stage 2)

`src/detect.cpp` transcribes a board screenshot into exactly the
solver's input format, deriving everything from the image itself (no
assumed board size, position, or bonus layout):

1. Locate the board: gradient profiles → candidate grid lattices per
   axis → joint row/column verification → per-line snapping. The board
   is usually a sub-rectangle of the screenshot, never assumed to be
   full-frame.
2. Classify each cell from its interior: start marker (purple `+`),
   tile (one dominant centred glyph), bonus cell (colour family plus
   the printed DL/TL/DW/TW label), or plain empty.
3. Read tile letters by template matching against glyph masks rendered
   from open fonts (`tools/gen_templates.py` →
   `include/glyph_templates.h`), with structural letterform checks for
   the confusable O/P/Q/R set.
4. Cells a tile covers cannot show their bonus; a known-layout
   fingerprint (`tools/gen_layouts.py` → `include/known_layouts.h`,
   generated from `shared/vectors.json`) fills only those cells, and
   only when no visible bonus contradicts the layout and agreement is
   overwhelming. Visible detections always win.
5. Find the rack as a row of tile-coloured squares below the board
   (largest size cluster, so smaller tile rows elsewhere on screen are
   ignored) and read its letters the same way.

Image decoding uses the single-header stb_image (`third_party/`,
MIT/public-domain). The offline harness prints a transcription as JSON:

```
WordsHelperDetect <image.png|jpg> [--vectors shared/vectors.json --vector <id>]
```

With `--vectors/--vector` it also feeds the detected board to the
solver (borrowing only that vector's letter values, bingo settings and
dictionary) and verifies the returned move with the independent
checker.

## Screenshot test flow (app)

The GUI's **Open screenshot...** button (or drag-and-drop onto the
window) runs detection on the image and solves it with the per-game
dictionary compiled into the executable (the NASPA NWL2023 list for
Scrabble, the extracted list for Words With Friends — sources in
`shared/dictionary/`, see `shared/DICTIONARY.md`; no dictionary files
are needed next to the exe). The window shows the screenshot with the detected board
outlined in yellow, the start cell in cyan, and the best move's cells
highlighted in green, plus a text panel with the detected board,
bonuses, rack, and the suggested move in plain terms. When no board is
found, the rack can't be read, or no legal move exists, the panel says
exactly that instead of suggesting anything. Analysis runs on a worker
thread; a 15x15 board can take a few seconds.

CI detection tests run on procedurally generated synthetic boards
(`tools/gen_fixtures.py` → `tests/fixtures/`, each with a ground-truth
JSON): two styles (light and dark), known and random bonus layouts,
sizes 9–15. Real screenshots are personal and are never committed;
they are verified locally with the harness instead.

## Auto-update (Stage 3)

On launch the app checks GitHub Releases for its channel by itself
(the **Auto-update** checkbox, on by default, persisted as
`autoupdate=On|Off` in `WordsHelper.ini` next to the channel). A newer
version is downloaded in the background and SHA-256 verified; once it
is staged, a banner offers **Restart to update** (the updater helper
swaps the files and relaunches) or **Later** (dismissed for the
session). The banner never appears while an analysis is running — it
waits for the analysis to finish. The manual **Check for updates**
button keeps the Stage 1 flow (prompt, then download + apply at once).

## Live mode (Stage 3)

**Pick window...** lists the visible top-level windows (title +
process); pick the game — PlayScrabble in a browser window, or Google
Play Games. **Start live** then captures that window's client area
about once a second (`src/win_live.cpp`: `PrintWindow` with
`PW_RENDERFULLCONTENT`, so browser windows render even when covered,
with a screen-copy fallback) and runs the same detect → solve path as
a screenshot. A board is solved once it has been seen unchanged in two
consecutive frames (`SettleTracker` in `src/live.cpp`); solving takes
a few seconds, and the previous move stays on the overlay meanwhile.

The overlay is a transparent, always-on-top window placed exactly over
the game's client area. It draws the board outline, the best move's
cells in green, and a "WORD - NN pts" label. It is click-through and
no-activate (`WS_EX_TRANSPARENT | WS_EX_NOACTIVATE`), tracks the game
window as it moves or resizes (the app runs per-monitor DPI aware, so
all geometry is physical pixels), and hides when the game is
minimized, closed, or its board is no longer visible. It is
show-only: nothing ever sends input to the game.

The coordinate mapping (captured frame → client area → screen) and
the settle tracking are pure code in `src/live.cpp`, unit-tested by
`tests/live_tests.cpp`; the update decision logic is covered by
`tests/updater_tests.cpp`. The capture, overlay, and GUI themselves
can only be exercised on a real desktop.

## Building with Visual Studio

1. Open this `windows/` folder in Visual Studio (File → Open → Folder);
   it is a CMake project. Or from a developer prompt:

   ```
   cmake -S . -B build -A x64
   cmake --build build --config Release
   ctest --test-dir build -C Release --output-on-failure
   ```

2. Binaries land in `build\<config>\`: `WordsHelper.exe`,
   `WordsHelperUpdater.exe`, `solver_tests.exe`.

The solver library and the tests also build on Linux/macOS with any
C++17 compiler, which is how they are verified during development:

```
cmake -S . -B build
cmake --build build
ctest --test-dir build --output-on-failure
```

(The GUI target is skipped off Windows; the updater's network and
process steps are compiled only for Windows.)

To change the version, pass `-DWORDS_HELPER_VERSION=1.2.3` to CMake;
the default is `1.0.0-beta.1`. The same value is compiled into the app
and used for update comparisons.

## How CI builds it

CI uses a `windows-latest` runner: configure with CMake, build in
Release, run `ctest`, then package `WordsHelper.exe` and
`WordsHelperUpdater.exe` (the dictionaries are compiled into
`WordsHelper.exe`) into
`WordsHelper-<version>.zip` (with
Compress-Archive) together with a `WordsHelper-<version>.zip.sha256`
asset on the GitHub release. The app's updater downloads exactly those
assets from `brandonmathew/Words-Helper` releases: Beta channel takes
the newest release including prereleases, Stable takes the newest
non-prerelease.

## SmartScreen

Builds are unsigned. On first run Windows SmartScreen will show
"Windows protected your PC" for the downloaded executables; choose
"More info" → "Run anyway". This is expected until code signing is set
up in a later stage.

## Notes

- No screen capture, overlay, or auto-play code exists yet; those
  arrive in later stages. The Start/Stop buttons currently only update
  the status text ("Capture arrives in a later stage").
- Attribution: MakoaLLC. The solver algorithm description is credited
  in `shared/ATTRIBUTION.md`.
