# Words Helper

Words Helper reads a word tile game board from the screen, finds the best
move, and shows it as an overlay. It is show-only: the player plays the
move themselves.

- `android/` — Android app (Kotlin, Gradle). Status: Stage 1 in progress.
- `windows/` — Windows desktop app (C++, CMake).
- `shared/` — the solver spec (`SPEC.md`), test vectors (`vectors.json`),
  dictionary note, and attribution shared by both solver cores.

Stage 1 covers the repo, the shared solver spec and vectors, both solver
cores, and app skeletons with in-app updaters. Screen capture, board
detection, and the overlay arrive in later stages.

Words Helper is a MakoaLLC project. The solver algorithm is loosely based
on an MIT-licensed project — see `shared/ATTRIBUTION.md`.
