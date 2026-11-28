# Dictionary note

The solver takes its dictionary as an input (see SPEC.md). Stage 1 ships
**no full game word list**: the only dictionaries in this repo are the tiny
hand-built lists inside `vectors.json`, which exist to test the solver.

Sourcing the real dictionaries is a Stage 5 task. Words With Friends and
Scrabble use different word lists, and each game's list must be sourced
with a licence/terms check before it ships in the app. Until then, no
full word list is bundled, downloaded, or copied from any other project.
