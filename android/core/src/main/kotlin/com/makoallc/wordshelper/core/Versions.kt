package com.makoallc.wordshelper.core

/**
 * Release version comparison and channel selection for the in-app
 * updater (issue #53). Pure logic, no Android dependencies, so it is
 * unit-tested on the JVM.
 *
 * The bug this replaces: the updater took the FIRST release in the
 * GitHub API array that matched the channel. The API does not return
 * this repo's releases in version order (every release shares the
 * same created_at, and the array currently starts with
 * v1.0.0-beta.9), so the updater concluded beta.9 was the newest
 * beta and never offered beta.10..beta.19. Selection must take the
 * HIGHEST version among the channel's releases.
 */

/** Compare semver-ish names: "1.0.0-beta.2" > "1.0.0-beta.1", release > its betas. */
fun compareVersions(a: String, b: String): Int {
    fun parse(v: String): Pair<List<Int>, List<String>> {
        val clean = v.removePrefix("v")
        val parts = clean.split("-", limit = 2)
        val core = parts[0].split(".").map { it.toIntOrNull() ?: 0 }
        val pre = if (parts.size > 1) parts[1].split(".") else emptyList()
        return core to pre
    }
    val (coreA, preA) = parse(a)
    val (coreB, preB) = parse(b)
    for (i in 0 until maxOf(coreA.size, coreB.size)) {
        val x = coreA.getOrElse(i) { 0 }
        val y = coreB.getOrElse(i) { 0 }
        if (x != y) return x.compareTo(y)
    }
    if (preA.isEmpty() && preB.isEmpty()) return 0
    if (preA.isEmpty()) return 1 // release beats prerelease
    if (preB.isEmpty()) return -1
    for (i in 0 until maxOf(preA.size, preB.size)) {
        if (i >= preA.size) return -1
        if (i >= preB.size) return 1
        val x = preA[i]
        val y = preB[i]
        val xn = x.toIntOrNull()
        val yn = y.toIntOrNull()
        val cmp = if (xn != null && yn != null) xn.compareTo(yn) else x.compareTo(y)
        if (cmp != 0) return cmp
    }
    return 0
}

/** The fields of a GitHub release the updater's selection depends on. */
data class ReleaseInfo(val tag: String, val prerelease: Boolean, val draft: Boolean)

/**
 * The release a channel should offer: the highest version among the
 * channel's non-draft releases, regardless of the order the API
 * returned them in. BETA channel = prereleases; STABLE = full releases.
 */
fun pickLatestRelease(releases: List<ReleaseInfo>, betaChannel: Boolean): ReleaseInfo? =
    releases
        .filter { !it.draft && it.prerelease == betaChannel }
        .maxWithOrNull { x, y -> compareVersions(x.tag, y.tag) }
