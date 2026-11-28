# Words Helper — Android

Stage 1 Android half: the Kotlin solver core (same contract as
`shared/SPEC.md`) and a minimal app with the in-app updater.

## Layout

- `core/` — pure Kotlin/JVM solver (`Solver.kt`): parameterised by
  board size, bonus map, start cell, letter values and bingo; no game
  constants are hard-coded. Its tests run `shared/vectors.json`
  (synthetic cases by exact expectation; the three real-board fixtures
  are verified by an independent legality/scoring checker in the tests
  and pinned to the C++ core's reference results).
- `app/` — the Android app (added in the app-skeleton change): start
  screen with version and update channel, Start/Stop placeholders for
  later stages, and the updater (GitHub Releases check, in-app
  download, SHA-256 verify, one-tap system install, Stable/Beta
  channel).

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
