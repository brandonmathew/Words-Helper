# Words Helper — Android

The Kotlin solver core (same contract as `shared/SPEC.md`), the
offline board detector (Stage 2), live capture with the overlay
(Stage 3/4), and the app with the in-app updater.

## Layout

- `core/` — pure Kotlin/JVM: the solver (`Solver.kt`, parameterised by
  board size, bonus map, start cell, letter values and bingo; no game
  constants are hard-coded), the detector (`Detect.kt`, a port of the
  Windows detector: board location, per-cell bonus/start/tile
  classification, template letter reading with structural arbitration,
  known-layout fingerprint completion, rack reading), and the app flow
  (`AppFlow.kt`: game profiles, per-game dictionary selection,
  detect -> profile -> solve). Tests run `shared/vectors.json`, the
  synthetic detection fixtures in `windows/tests/fixtures`, and the
  real per-game dictionaries in `shared/dictionary/`.
- `app/` — the Android app: start screen with version and update
  channel, the Stage 2 screenshot flow (pick a screenshot; the board,
  rack and best move are shown on the image), live capture
  (`CaptureService`: MediaProjection foreground service, settle-
  triggered automatic solving, touch-through overlay with the move and
  its score, Rescan; black capture frames are reported in plain words
  in case a game blocks capture), and the updater (GitHub Releases
  check, in-app download, SHA-256 verify, one-tap system install,
  Stable/Beta channel). The per-game dictionaries ship inside the APK
  as assets, copied from `shared/dictionary/` at build time.
- `tools/gen_kotlin_data.py` — regenerates the detector's data tables
  (`GlyphTemplates.kt`, `KnownLayouts.kt`) from the Windows headers.

## Building

CI (GitHub Actions, job `android`) runs:

```
./gradlew :core:test :app:assembleRelease
```

Release signing comes from the environment (dedicated Words Helper
keystore, held in GitHub secrets):

- `WH_KEYSTORE_FILE`, `WH_KEYSTORE_PASSWORD`, `WH_KEY_ALIAS`,
  `WH_KEY_PASSWORD`
- `WH_VERSION_CODE` (git commit count, monotonic), `WH_VERSION_NAME`

Without `WH_KEYSTORE_FILE`, release builds fall back to the debug
signing config so local builds still work.

Attribution: MakoaLLC. The solver algorithm description is credited in
`shared/ATTRIBUTION.md`.
