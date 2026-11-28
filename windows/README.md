# Words Helper — Windows

Stage 1 Windows half: the C++ solver core (same contract as
`shared/SPEC.md`), a minimal Win32 front end, and the self-update path.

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
  `WordsHelper.ini` next to the exe), Start/Stop placeholders, and
  Check for updates.
- `src/updater_main.cpp` — `WordsHelperUpdater` helper: waits for the
  main process to exit, extracts the update zip over the install
  directory, and relaunches the main exe.
- `tests/` — `solver_tests` runner plus `checker.cpp`, an independent
  legality/scoring checker that does not share code with the solver.
  Results are printed to stdout and written to `vector-results.txt`
  next to the test executable, one line per vector:
  `<id> <word|NULL> <score> <direction> <startRow,startCol>`
  (a null move prints `<id> NULL 0 - -`).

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
`WordsHelperUpdater.exe` into `WordsHelper-<version>.zip` (with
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
