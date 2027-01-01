package zed.rainxch.core.domain.system

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RepoMatchScoringTest {
    @Test
    fun sameNameDifferentPackageRanksPackageMatchFirst() {
        val matching =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.30,
                packageName = "io.github.munzzyy.tern",
                appLabel = "Tern",
                installedVersionName = "0.8.1",
                repoOwner = "Munzzyy",
                repoName = "tern",
            )
        val unrelated =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.30,
                packageName = "io.github.munzzyy.tern",
                appLabel = "Tern",
                installedVersionName = "0.8.1",
                repoOwner = "someoneelse",
                repoName = "tern",
            )
        assertTrue(matching.packageScore > unrelated.packageScore)
        assertTrue(matching.confidence > unrelated.confidence)
    }

    @Test
    fun versionMatchBoostsAndNewerInstalledPenalizes() {
        assertEquals(0.10, RepoMatchScoring.versionSignal("1.2.3", "v1.2.3"), 0.0001)
        assertEquals(0.10, RepoMatchScoring.versionSignal("1.2.3-abc123", "1.2.3"), 0.0001)
        assertEquals(0.0, RepoMatchScoring.versionSignal("1.2.3", "v1.4.0"), 0.0001)
        assertEquals(-0.10, RepoMatchScoring.versionSignal("2.0.0", "v1.4.0"), 0.0001)
        assertEquals(0.0, RepoMatchScoring.versionSignal(null, "v1.4.0"), 0.0001)
        assertEquals(0.0, RepoMatchScoring.versionSignal("1.2.3", null), 0.0001)
    }

    @Test
    fun signatureMatchIsStrongEvidenceAutoLinks() {
        val breakdown =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.55,
                packageName = "com.follow.clash",
                appLabel = "FlClash",
                installedVersionName = "0.8.86",
                repoOwner = "chen08209",
                repoName = "FlClash",
                latestReleaseTag = "v0.8.86",
                signatureMatchesRepo = true,
            )
        assertEquals(0.15, breakdown.signatureScore, 0.0001)
        assertEquals(0.10, breakdown.versionScore, 0.0001)
        assertTrue(breakdown.strongEvidence)
        assertTrue(breakdown.confidence >= 0.85)
    }

    @Test
    fun reverseMatchConcatenatedLabelWithGenericRepoPrefix() {
        val score =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "ApexDrama",
                packageName = "com.example.player",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                repoDescription = "ApexDrama short drama client",
                installedVersionName = "1.10.1",
                releaseTags = listOf("v1.10.1"),
            )
        assertTrue(score >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
    }

    @Test
    fun reverseMatchSimilarNamesStayBelowThreshold() {
        val unrelated =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "ApexPlayer",
                packageName = "com.example.player",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                installedVersionName = "1.10.1",
                releaseTags = listOf("v1.10.1"),
            )
        val shortLabel =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "Apex",
                packageName = "com.example.player",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
            )
        assertFalse(unrelated >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
        assertFalse(shortLabel >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
    }

    @Test
    fun reverseMatchAssetNameExactLabelAndVersion() {
        val score =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "ApexDrama",
                packageName = "com.example.player",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                installedVersionName = "1.10.1",
                releaseTags = listOf("v1.10.1"),
                assetNames = listOf("ApexDrama_v1.10.1_arm64-v8a.apk"),
            )
        assertTrue(score >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
        val breakdown =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.30,
                packageName = "com.example.player",
                appLabel = "ApexDrama",
                installedVersionName = "1.10.1",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                latestReleaseTag = "v1.10.1",
                assetNames = listOf("ApexDrama_v1.10.1_arm64-v8a.apk"),
            )
        assertEquals(0.15, breakdown.assetScore, 0.0001)
        assertTrue(breakdown.strongEvidence)
        assertTrue(breakdown.confidence >= 0.85)
    }

    @Test
    fun reverseMatchChineseLabelEnglishRepoViaPackageAndAsset() {
        val score =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "短剧播放器",
                packageName = "com.sxuan.apexdrama",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                repoDescription = "短剧播放器 ApexDrama client",
                installedVersionName = "1.10.1",
                releaseTags = listOf("v1.10.1"),
                assetNames = listOf("ApexDrama_v1.10.1_arm64-v8a.apk"),
            )
        assertTrue(score >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
        val unrelated =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "短剧播放器",
                packageName = "com.other.video",
                repoOwner = "someone",
                repoName = "movie-box",
                installedVersionName = "1.10.1",
                releaseTags = listOf("v1.10.1"),
                assetNames = listOf("MovieBox_v1.10.1.apk"),
            )
        assertFalse(unrelated >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
    }

    @Test
    fun pinyinAssetExactWithVersionAndHomophoneSupporting() {
        val exact =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "短剧播放器",
                packageName = "com.example.player",
                repoOwner = "someone",
                repoName = "duanjubofangqi",
                installedVersionName = "2.0.0",
                releaseTags = listOf("v2.0.0"),
                assetNames = listOf("duanjubofangqi_v2.0.0.apk"),
            )
        assertTrue(exact >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
        assertEquals(
            RepoMatchScoring.PinyinMatch.FUZZY,
            RepoMatchScoring.pinyinMatchKind("短剧播放器", "duanjubofanqi"),
        )
        assertEquals(
            RepoMatchScoring.PinyinMatch.INITIALS,
            RepoMatchScoring.pinyinMatchKind("短剧播放器", "djbfq"),
        )
        assertEquals(
            RepoMatchScoring.PinyinMatch.NONE,
            RepoMatchScoring.pinyinMatchKind("短剧播放器", "yinyuebofangqi"),
        )
        // Pinyin alone, no version or package evidence, stays below.
        val alone =
            RepoMatchScoring.scoreAppForRepo(
                appLabel = "短剧播放器",
                packageName = "com.example.player",
                repoOwner = "someone",
                repoName = "duanjubofangqi",
            )
        assertFalse(alone >= RepoMatchScoring.REVERSE_CONFIDENT_THRESHOLD)
    }

    @Test
    fun strongEvidenceAutoLinksSoftStaysSuggestion() {
        val assetVersion =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.55,
                packageName = "com.sxuan.apexdrama",
                appLabel = "ApexDrama",
                installedVersionName = "1.10.1",
                repoOwner = "Sxuan-Coder",
                repoName = "open-apex-drama",
                latestReleaseTag = "v1.10.1",
                assetNames = listOf("ApexDrama_v1.10.1_arm64-v8a.apk"),
            )
        assertTrue(assetVersion.strongEvidence)
        assertTrue(assetVersion.confidence >= 0.85)

        val signature =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.55,
                packageName = "com.example.player",
                appLabel = "Player",
                installedVersionName = "2.0.0",
                repoOwner = "someone",
                repoName = "player",
                signatureMatchesRepo = true,
            )
        assertTrue(signature.strongEvidence)
        assertTrue(signature.confidence >= 0.85)

        val soft =
            RepoMatchScoring.scoreSearchSuggestion(
                baseConfidence = 0.55,
                packageName = "com.example.player",
                appLabel = "短剧播放器",
                installedVersionName = "2.0.0",
                repoOwner = "someone",
                repoName = "duanjubofangqi",
            )
        assertFalse(soft.strongEvidence)
        assertTrue(soft.confidence <= 0.80)
    }
}
