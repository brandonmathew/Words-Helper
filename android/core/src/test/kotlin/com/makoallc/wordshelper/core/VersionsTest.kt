package com.makoallc.wordshelper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #53 regression tests: the updater picked the first release in
 * the GitHub API array matching the channel. The API does not return
 * this repo's releases in version order (all share one created_at),
 * so on 2026-11-28 the array STARTED with v1.0.0-beta.9 and the
 * updater told an installed beta.18 that beta.9 was "the latest
 * beta". These tests feed the real observed order and require the
 * highest version to win.
 */
class VersionsTest {

    // The exact order the live releases API returned on 2026-11-28
    // (all prereleases, none drafts). beta.19 is the true newest.
    private val realApiOrder = listOf(
        "v1.0.0-beta.9", "v1.0.0-beta.8", "v1.0.0-beta.7", "v1.0.0-beta.6",
        "v1.0.0-beta.5", "v1.0.0-beta.4", "v1.0.0-beta.3", "v1.0.0-beta.2",
        "v1.0.0-beta.19", "v1.0.0-beta.18", "v1.0.0-beta.17", "v1.0.0-beta.16",
        "v1.0.0-beta.15", "v1.0.0-beta.14", "v1.0.0-beta.13", "v1.0.0-beta.12",
        "v1.0.0-beta.11", "v1.0.0-beta.10", "v1.0.0-beta.1",
    ).map { ReleaseInfo(it, prerelease = true, draft = false) }

    @Test
    fun betaChannelPicksHighestVersionNotFirstApiMatch() {
        val picked = pickLatestRelease(realApiOrder, betaChannel = true)
        assertEquals("v1.0.0-beta.19", picked?.tag)
    }

    @Test
    fun betaChannelPicksBeta20WhereverItLandsInTheArray() {
        val withBeta20 = listOf(
            ReleaseInfo("v1.0.0-beta.20", prerelease = true, draft = false),
        ) + realApiOrder
        assertEquals("v1.0.0-beta.20", pickLatestRelease(withBeta20, betaChannel = true)?.tag)
        val beta20Last = realApiOrder +
            ReleaseInfo("v1.0.0-beta.20", prerelease = true, draft = false)
        assertEquals("v1.0.0-beta.20", pickLatestRelease(beta20Last, betaChannel = true)?.tag)
    }

    @Test
    fun draftsAndOtherChannelAreExcluded() {
        val mixed = realApiOrder + listOf(
            ReleaseInfo("v1.0.0-beta.99", prerelease = true, draft = true),
            ReleaseInfo("v1.0.0", prerelease = false, draft = false),
            ReleaseInfo("v0.9.0", prerelease = false, draft = false),
        )
        assertEquals("v1.0.0-beta.19", pickLatestRelease(mixed, betaChannel = true)?.tag)
        assertEquals("v1.0.0", pickLatestRelease(mixed, betaChannel = false)?.tag)
        assertNull(pickLatestRelease(emptyList(), betaChannel = true))
        assertNull(
            pickLatestRelease(
                listOf(ReleaseInfo("v1.0.0", prerelease = false, draft = false)),
                betaChannel = true,
            ),
        )
    }

    @Test
    fun compareVersionsOrdersTheWholeBetaSequenceNumerically() {
        val tags = (1..20).map { "1.0.0-beta.$it" }
        for (i in 0 until tags.size - 1) {
            assertTrue(
                "${tags[i]} < ${tags[i + 1]}",
                compareVersions(tags[i], tags[i + 1]) < 0,
            )
            assertTrue(
                "${tags[i + 1]} > ${tags[i]}",
                compareVersions(tags[i + 1], tags[i]) > 0,
            )
        }
        assertEquals(0, compareVersions("1.0.0-beta.9", "v1.0.0-beta.9"))
        // A full release beats every one of its betas.
        assertTrue(compareVersions("1.0.0", "1.0.0-beta.20") > 0)
        assertTrue(compareVersions("1.0.0-beta.20", "1.0.0") < 0)
    }
}
