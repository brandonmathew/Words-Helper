package com.makoallc.wordshelper.core

/**
 * App flow (Stage 2): the detect -> profile -> solve path the app
 * calls, a Kotlin port of windows/src/app_flow.cpp so CI tests exercise
 * exactly what the app runs (see AppFlowTest).
 */

/**
 * A game's scoring profile: letter values, bingo bonus, and how many
 * tiles earn it. The detector reports which known layout a board
 * matched (Detection.fingerprintName); the profile follows that match.
 */
data class GameProfile(
    val name: String,
    /** Letter -> points, including '?' = 0. */
    val letterValues: Map<Char, Int>,
    val bingoBonus: Int,
    val bingoTiles: Int = 7,
    /** Which bundled dictionary belongs to this game: "scrabble" or "wwf". */
    val dictionaryId: String,
    /**
     * True when the game was inferred (board size) rather than matched
     * to a known layout, so the UI can say the profile — and with it
     * the dictionary — was assumed.
     */
    val assumed: Boolean = false,
)

private fun wwfProfile(assumed: Boolean = false): GameProfile = GameProfile(
    name = "Words With Friends",
    dictionaryId = "wwf",
    letterValues = mapOf(
        'A' to 1, 'B' to 4, 'C' to 4, 'D' to 2, 'E' to 1, 'F' to 4,
        'G' to 3, 'H' to 3, 'I' to 1, 'J' to 10, 'K' to 5, 'L' to 2,
        'M' to 4, 'N' to 2, 'O' to 1, 'P' to 4, 'Q' to 10, 'R' to 1,
        'S' to 1, 'T' to 1, 'U' to 2, 'V' to 5, 'W' to 4, 'X' to 8,
        'Y' to 3, 'Z' to 10, '?' to 0,
    ),
    bingoBonus = 35,
    bingoTiles = 7,
    assumed = assumed,
)

private fun scrabbleProfile(assumed: Boolean = false): GameProfile = GameProfile(
    name = "Scrabble",
    dictionaryId = "scrabble",
    letterValues = mapOf(
        'A' to 1, 'B' to 3, 'C' to 3, 'D' to 2, 'E' to 1, 'F' to 4,
        'G' to 2, 'H' to 4, 'I' to 1, 'J' to 8, 'K' to 5, 'L' to 1,
        'M' to 3, 'N' to 1, 'O' to 1, 'P' to 3, 'Q' to 10, 'R' to 1,
        'S' to 1, 'T' to 1, 'U' to 1, 'V' to 4, 'W' to 4, 'X' to 8,
        'Y' to 4, 'Z' to 10, '?' to 0,
    ),
    bingoBonus = 50,
    bingoTiles = 7,
    assumed = assumed,
)

/**
 * Picks the scoring profile for a detection: the matched known layout
 * when there is one, otherwise a size-based fallback (15 -> Scrabble,
 * 11 -> Words With Friends, any other size -> Scrabble, the general
 * fallback). Assumed profiles are flagged via GameProfile.assumed.
 */
fun profileForDetection(det: Detection): GameProfile {
    if (det.fingerprintUsed) {
        if (det.fingerprintName.contains("Words With Friends")) return wwfProfile()
        if (det.fingerprintName.contains("Scrabble")) return scrabbleProfile()
    }
    // No layout match: fall back by size, flagged as assumed. 15x15 is
    // the standard Scrabble board; the 11x11 board is Words With
    // Friends. Any other size is an unknown game: fall back to
    // Scrabble, the general default.
    return if (det.size == 11) wwfProfile(assumed = true) else scrabbleProfile(assumed = true)
}

/**
 * The profile for a board size the USER picked in manual framing
 * (issue #50): 11x11 is Words With Friends, 15x15 is Scrabble. The
 * choice is deliberate, not inferred, so the profile is not flagged
 * assumed; any other size falls back to the size rules of
 * [profileForDetection], flagged assumed.
 */
fun profileForSize(size: Int): GameProfile = when (size) {
    11 -> wwfProfile()
    15 -> scrabbleProfile()
    else -> if (size == 11) wwfProfile(assumed = true) else scrabbleProfile(assumed = true)
}

/**
 * The two bundled per-game word lists. Each game validates words
 * against its own list, so the app loads both and the analysis picks
 * the one matching the detected game (see shared/DICTIONARY.md for
 * provenance). Either may be empty if its data was not loaded.
 */
data class DictionarySet(
    val scrabble: List<String> = emptyList(), // NASPA NWL2023
    val wwf: List<String> = emptyList(), // Words With Friends list
)

/** Display name of a bundled dictionary ("scrabble" / "wwf"), for the result panel. */
fun dictionaryDisplayName(dictionaryId: String): String =
    if (dictionaryId == "wwf") "Words With Friends (community list)"
    else "Scrabble (NASPA NWL2023)"

/** The word list in [set] belonging to the given profile's game. */
fun dictionaryForProfile(set: DictionarySet, profile: GameProfile): List<String> =
    if (profile.dictionaryId == "wwf") set.wwf else set.scrabble

/**
 * Parses word-list text (one word per line, any case). Keeps entries of
 * 2+ ASCII letters, uppercases and de-duplicates them. Returns null and
 * sets [error] when the text holds no usable words. This is the one
 * parser behind both the bundled assets and the tests.
 */
fun parseDictionaryText(text: String): Pair<List<String>, String?> {
    val seen = sortedSetOf<String>()
    for (rawLine in text.split('\n')) {
        val line = rawLine.trim(' ', '\t', '\r', '\n', '\u000C', '\u000B')
        if (line.isEmpty()) continue
        var ok = true
        val w = StringBuilder(line.length)
        for (ch in line) {
            if (ch !in 'A'..'Z' && ch !in 'a'..'z') {
                ok = false
                break
            }
            w.append(ch.uppercaseChar())
        }
        if (ok && w.length >= 2) seen.add(w.toString())
    }
    if (seen.isEmpty()) return Pair(emptyList(), "dictionary text has no usable words")
    return Pair(seen.toList(), null)
}

/** Builds the solver Problem for a detection under a profile and a dictionary. */
fun problemFromDetection(
    det: Detection,
    profile: GameProfile,
    dictionary: List<String>,
): Problem = Problem(
    size = det.size,
    bonuses = det.bonuses,
    startRow = det.startRow,
    startCol = det.startCol,
    letterValues = profile.letterValues,
    bingoBonus = profile.bingoBonus,
    bingoTiles = profile.bingoTiles,
    board = det.board,
    rack = det.rack,
    dictionary = dictionary,
)

enum class AnalysisStatus {
    Ok, // a best move was found
    NoBoard, // no board lattice found in the image
    NoDictionary, // no dictionary loaded: detection shown, no move
    NoRack, // no readable rack tiles: cannot solve
    NoMove, // solved, but no legal move exists
}

data class Analysis(
    val status: AnalysisStatus,
    /** Valid unless status == NoBoard. */
    val detection: Detection = Detection(),
    /** Valid when detection.ok. */
    val profile: GameProfile? = null,
    /** Set only when status == Ok. */
    val move: Move? = null,
    /** Size of the list actually used. */
    val dictionaryWords: Int = 0,
    /** "scrabble"/"wwf": list actually used. */
    val dictionaryId: String = "",
    /** Display name of the list used. */
    val dictionaryName: String = "",
    /**
     * True when the profile's own list was missing and the other
     * game's list was used instead; the UI states this honestly.
     */
    val dictionaryFallback: Boolean = false,
    /** Rack slots with no readable letter. */
    val rackUnreadable: Int = 0,
    /** Plain-language summary of the outcome. */
    val message: String = "",
)

/**
 * Runs detect -> profile -> solve on an already decoded image. The
 * dictionary matching the detected game is picked from [dicts]; if
 * that list is empty but the other game's is loaded, the other list
 * is used and flagged (Analysis.dictionaryFallback). If neither is
 * loaded the status is NoDictionary — detection results are still
 * returned so the UI can show them.
 */
fun analyzeImage(img: RasterImage, dicts: DictionarySet): Analysis {
    val detection = detectBoard(img)
    if (!detection.ok) {
        return Analysis(
            status = AnalysisStatus.NoBoard,
            detection = detection,
            message = "No board could be found in this image.",
        )
    }
    return analyzeDetection(detection, dicts)
}

/**
 * The profile -> solve half of [analyzeImage], for callers that
 * already hold a [Detection] (the live loop detects once per frame
 * for its settle tracking and solves the settled detection).
 * [profileOverride] replaces the detection-derived profile — manual
 * framing (issue #50) picks the game by the size the user chose.
 */
fun analyzeDetection(
    detection: Detection,
    dicts: DictionarySet,
    profileOverride: GameProfile? = null,
): Analysis {
    require(detection.ok) { "analyzeDetection needs a successful detection" }
    val profile = profileOverride ?: profileForDetection(detection)
    var rackUnreadable = 0
    for (ch in detection.rackDisplay) if (ch == '?') rackUnreadable++
    // Pick the word list for the detected game. If that list is
    // missing but the other game's is loaded, use it and flag the
    // substitution so the UI can state it honestly.
    var dictionary = dictionaryForProfile(dicts, profile)
    var dictionaryId = profile.dictionaryId
    var dictionaryFallback = false
    if (dictionary.isEmpty()) {
        val other = if (profile.dictionaryId == "wwf") dicts.scrabble else dicts.wwf
        if (other.isNotEmpty()) {
            dictionary = other
            dictionaryId = if (profile.dictionaryId == "wwf") "scrabble" else "wwf"
            dictionaryFallback = true
        }
    }
    val base = Analysis(
        status = AnalysisStatus.Ok,
        detection = detection,
        profile = profile,
        dictionaryWords = dictionary.size,
        dictionaryId = dictionaryId,
        dictionaryName = dictionaryDisplayName(dictionaryId),
        dictionaryFallback = dictionaryFallback,
        rackUnreadable = rackUnreadable,
    )
    if (dictionary.isEmpty()) {
        return base.copy(
            status = AnalysisStatus.NoDictionary,
            message = "Board detected, but no dictionary is loaded, so no move can be suggested.",
        )
    }
    if (detection.rack.isEmpty()) {
        return base.copy(
            status = AnalysisStatus.NoRack,
            message = "Board detected, but none of the rack tiles could be read, so no move can be suggested.",
        )
    }
    val move = Solver.findBestMove(problemFromDetection(detection, profile, dictionary))
    if (move == null) {
        return base.copy(
            status = AnalysisStatus.NoMove,
            message = "No legal move exists for this board and rack.",
        )
    }
    return base.copy(
        status = AnalysisStatus.Ok,
        move = move,
        message = "Best move: ${move.word} for ${move.score} points.",
    )
}

/**
 * Manual-framing analysis (issue #50): the shipped app flow. The
 * board is read from the user-framed [boardRect] at the user-picked
 * [size] (which also picks the game profile — 11 = Words With
 * Friends, 15 = Scrabble), and the rack from [rackRect], or not read
 * at all when [rackRect] is null (the user chose "No rack"). No part
 * of the automatic board/rack finding runs here.
 */
fun analyzeFramed(
    img: RasterImage,
    boardRect: IntRect,
    size: Int,
    rackRect: IntRect?,
    dicts: DictionarySet,
): Analysis {
    val detection = detectFramed(img, boardRect, size, rackRect)
    if (!detection.ok) {
        return Analysis(
            status = AnalysisStatus.NoBoard,
            detection = detection,
            message = "The framed board area could not be read — try framing it again.",
        )
    }
    return analyzeFramedDetection(detection, size, rackRect != null, dicts)
}

/**
 * The solve half of [analyzeFramed] for a detection the caller
 * already holds (the live loop detects once per frame for settle
 * tracking). Honest no-rack reporting: when the rack came back empty,
 * the message says "No rack found" — letters are never invented from
 * UI chrome. Framed rack slots are never "unreadable" (each slot is
 * a letter, a blank, or empty by construction), so the unreadable
 * count is zeroed for framed detections.
 */
fun analyzeFramedDetection(
    detection: Detection,
    size: Int,
    rackFramed: Boolean,
    dicts: DictionarySet,
): Analysis {
    val a = analyzeDetection(detection, dicts, profileForSize(size))
        .copy(rackUnreadable = 0)
    if (a.status != AnalysisStatus.NoRack) return a
    return a.copy(
        message = if (rackFramed) {
            "No rack found in the framed rack area, so no move can be suggested."
        } else {
            "No rack found — you chose \"No rack\" when framing, so no move can be suggested."
        },
    )
}
