#pragma once
#include <string>

#include "solver.h"

namespace wordshelper {

// Independent verification of a returned move, written separately from
// the solver: rebuilds the resulting board, re-derives the main word and
// every cross word from the grid, checks all legality rules from
// SPEC.md, and recomputes the score from scratch. Returns true when the
// move is legal and its score agrees; otherwise sets *error.
bool verifyMove(const Problem& problem, const Move& move, std::string* error);

} // namespace wordshelper
