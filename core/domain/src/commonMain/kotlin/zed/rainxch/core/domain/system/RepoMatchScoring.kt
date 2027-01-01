package zed.rainxch.core.domain.system

import zed.rainxch.core.domain.utils.VersionMath

object RepoMatchScoring {
    fun packageOwnerHint(packageName: String): String? {
        val segments = packageName.lowercase().split('.')
        if (segments.size < 3) return null
        if ((segments[0] == "io" || segments[0] == "com") && segments[1] == "github") {
            return segments[2].takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun packageTokens(packageName: String): Set<String> =
        packageName
            .lowercase()
            .split('.')
            .filter { it.isNotEmpty() && it !in GENERIC_PACKAGE_SEGMENTS }
            .toSet()

    fun normalizeName(value: String): String = value.lowercase().filter { it.isLetterOrDigit() }

    fun normalizeOwner(value: String): String = value.lowercase().filter { it != '-' && it != '_' }

    // CamelCase and separator tokenization shared by both match directions:
    // ApexDrama, apex-drama and apex_drama all tokenize to apex, drama.
    fun nameTokens(value: String): List<String> {
        val spaced =
            buildString {
                value.forEachIndexed { index, char ->
                    if (index > 0 && char.isUpperCase() && value[index - 1].isLowerCase()) {
                        append(' ')
                    }
                    append(char)
                }
            }
        return spaced
            .lowercase()
            .split('-', '_', ' ', '.', '/')
            .map { normalizeName(it) }
            .filter { it.isNotEmpty() && it !in GENERIC_PACKAGE_SEGMENTS }
    }

    fun repoCoreNorm(repoName: String): String =
        nameTokens(repoName)
            .dropWhile { it in GENERIC_REPO_PREFIXES }
            .joinToString("")

    // Whether a candidate carries any name or package signal for a repo.
    // Used to decide release verification eligibility without spending a
    // request on signal free suggestions.
    fun hasNameSignal(
        appLabel: String,
        packageName: String,
        repoOwner: String,
        repoName: String,
    ): Boolean {
        val tokens = packageTokens(packageName)
        val repoTokens = nameTokens(repoName)
        val coreNorm = repoCoreNorm(repoName)
        val labelNorm = normalizeName(appLabel)
        if (repoTokens.any { it in tokens }) return true
        if (tokens.any { normalizeName(it) == coreNorm || normalizeName(it) == labelNorm }) {
            return true
        }
        val ownerHint = packageOwnerHint(packageName)
        if (ownerHint != null && normalizeOwner(ownerHint) == normalizeOwner(repoOwner)) {
            return true
        }
        if (labelNorm.isNotEmpty() && (labelNorm == coreNorm || labelNorm == normalizeName(repoName))) {
            return true
        }
        return pinyinMatchKind(appLabel, coreNorm) != PinyinMatch.NONE
    }

    enum class PinyinMatch { NONE, INITIALS, FUZZY, EXACT }

    // Chinese label against a romanized name. Supporting signal only: the
    // callers combine it with version, package or description evidence.
    fun pinyinMatchKind(
        appLabel: String,
        romanizedNorm: String,
    ): PinyinMatch {
        if (romanizedNorm.isEmpty()) return PinyinMatch.NONE
        val full = PinyinNames.fullPinyin(appLabel) ?: return PinyinMatch.NONE
        if (full == romanizedNorm) return PinyinMatch.EXACT
        val initials = PinyinNames.initials(appLabel)
        if (initials != null && initials == romanizedNorm) return PinyinMatch.INITIALS
        val fuzzyFull = PinyinNames.fuzzyForm(full)
        val fuzzyTarget = PinyinNames.fuzzyForm(romanizedNorm)
        if (fuzzyFull == fuzzyTarget) return PinyinMatch.FUZZY
        val limit =
            if (full.length >= 10) {
                2
            } else if (full.length >= 6) {
                1
            } else {
                0
            }
        if (limit > 0 && PinyinNames.editDistance(fuzzyFull, fuzzyTarget) <= limit) {
            return PinyinMatch.FUZZY
        }
        return PinyinMatch.NONE
    }

    // Asset file names carry the app name and version the developer shipped:
    // ApexDrama_v1.10.1_arm64-v8a.apk. The base name is what remains after
    // version, architecture and generic tokens are stripped.
    fun assetBaseNorm(assetName: String): String =
        nameTokens(assetName.substringBeforeLast('.'))
            .filter { token ->
                token !in ASSET_GENERIC_TOKENS &&
                    token.none { it.isDigit() }
            }.joinToString("")

    fun assetVersionMatches(
        assetName: String,
        installedVersionName: String?,
    ): Boolean {
        if (installedVersionName.isNullOrBlank()) return false
        val assetNorm = normalizeName(assetName)
        val versionNorm = normalizeName(installedVersionName)
        return versionNorm.length >= 3 && assetNorm.contains(versionNorm)
    }

    fun scoreAppForRepo(
        appLabel: String,
        packageName: String,
        repoOwner: String,
        repoName: String,
        repoDescription: String? = null,
        installedVersionName: String? = null,
        releaseTags: List<String> = emptyList(),
        assetNames: List<String> = emptyList(),
    ): Double {
        val ownerHint = packageOwnerHint(packageName)
        val tokens = packageTokens(packageName)
        val repoTokens =
            repoName
                .lowercase()
                .split('-', '_', ' ', '.')
                .filter { it.isNotEmpty() && it !in GENERIC_PACKAGE_SEGMENTS }
        // Repo names often carry a generic prefix the installed label drops,
        // and labels concatenate words the repo separates: open-apex-drama
        // installs as ApexDrama. Compare separator free forms so that pair
        // scores as the exact label match it is.
        val coreTokens = repoTokens.dropWhile { it in GENERIC_REPO_PREFIXES }
        val labelNorm = normalizeName(appLabel)
        val repoNorm = normalizeName(repoName)
        val coreNorm = coreTokens.joinToString("") { normalizeName(it) }
        if (ownerHint == null && tokens.isEmpty() && repoTokens.isEmpty()) return 0.0
        var score = 0.0
        if (ownerHint != null && normalizeOwner(ownerHint) == normalizeOwner(repoOwner)) {
            score += REVERSE_OWNER_MATCH
        }
        val tokenMatch =
            repoTokens.any { it in tokens } ||
                tokens.any { normalizeName(it) == coreNorm || normalizeName(it) == labelNorm }
        if (tokenMatch) {
            score += REVERSE_TOKEN_MATCH
        }
        when {
            labelNorm.isNotEmpty() && (labelNorm == repoNorm || labelNorm == coreNorm) -> {
                score += REVERSE_EXACT_LABEL_MATCH
            }

            labelNorm.length >= REVERSE_PARTIAL_MIN_LENGTH &&
                coreNorm.isNotEmpty() &&
                (coreNorm.contains(labelNorm) || labelNorm.contains(coreNorm)) &&
                minOf(labelNorm.length, coreNorm.length) * 5 >=
                maxOf(labelNorm.length, coreNorm.length) * 3 -> {
                score += REVERSE_PARTIAL_LABEL_MATCH
            }
        }
        val contained =
            (repoTokens.isNotEmpty() && repoTokens.all { it in tokens }) ||
                (tokens.isNotEmpty() && tokens.all { it in repoTokens })
        if (contained) {
            score += REVERSE_FULL_CONTAINMENT_BONUS
        }
        if (descriptionMentionsApp(repoDescription, appLabel)) {
            score += REVERSE_DESCRIPTION_MATCH
        }
        val reverseAssetScore =
            assetSignal(
                appLabel = appLabel,
                packageName = packageName,
                installedVersionName = installedVersionName,
                assetNames = assetNames,
                exactWithVersion = REVERSE_ASSET_EXACT_VERSION,
                exactOnly = REVERSE_ASSET_EXACT,
                pinyinWithVersion = REVERSE_ASSET_PINYIN_VERSION,
                pinyinOnly = REVERSE_ASSET_PINYIN,
            )
        score += reverseAssetScore
        // Pinyin against the repo name supports a pairing that already has
        // evidence; alone it never reaches the threshold.
        val versionConfirmed =
            releaseTags.any { versionSignal(installedVersionName, it) > 0.0 }
        if (score > 0.0 || versionConfirmed || descriptionMentionsApp(repoDescription, appLabel)) {
            score +=
                when (pinyinMatchKind(appLabel, coreNorm)) {
                    PinyinMatch.EXACT -> REVERSE_PINYIN_EXACT
                    PinyinMatch.FUZZY -> REVERSE_PINYIN_FUZZY
                    PinyinMatch.INITIALS -> REVERSE_PINYIN_INITIALS
                    PinyinMatch.NONE -> 0.0
                }
        }
        // Version equality only confirms a pairing that already has a name
        // or package signal; alone it would match every same version app.
        if (score > 0.0 && releaseTags.isNotEmpty()) {
            score += releaseTags.maxOf { versionSignal(installedVersionName, it) }
        }
        val cap =
            if (reverseAssetScore >= REVERSE_ASSET_EXACT_VERSION) {
                STRONG_EVIDENCE_MAX
            } else {
                REVERSE_MAX_SCORE
            }
        return score.coerceIn(0.0, cap)
    }

    data class MatchSignalBreakdown(
        val packageScore: Double,
        val nameScore: Double,
        val versionScore: Double,
        val signatureScore: Double,
        val confidence: Double,
        val assetScore: Double = 0.0,
        val strongEvidence: Boolean = false,
    )

    // Cross validation for name search suggestions. Package and name signals
    // separate same name repos, the installed version against the latest
    // release tag confirms or doubts the pairing, and a signing fingerprint
    // already known for this repo is near proof. The result stays a
    // suggestion below the auto link threshold; only manifest and fingerprint
    // sources auto link.
    fun scoreSearchSuggestion(
        baseConfidence: Double,
        packageName: String,
        appLabel: String,
        installedVersionName: String?,
        repoOwner: String,
        repoName: String,
        repoDescription: String? = null,
        latestReleaseTag: String? = null,
        signatureMatchesRepo: Boolean = false,
        assetNames: List<String> = emptyList(),
    ): MatchSignalBreakdown {
        val ownerHint = packageOwnerHint(packageName)
        val tokens = packageTokens(packageName)
        val repoTokens = nameTokens(repoName)
        val coreNorm = repoCoreNorm(repoName)
        val labelNorm = normalizeName(appLabel)
        var packageScore = 0.0
        if (ownerHint != null && normalizeOwner(ownerHint) == normalizeOwner(repoOwner)) {
            packageScore += SEARCH_OWNER_MATCH
        }
        val matchedTokens = tokens.count { it in repoTokens }
        if (matchedTokens > 0) {
            packageScore += (matchedTokens * SEARCH_TOKEN_MATCH).coerceAtMost(SEARCH_TOKEN_CAP)
        }
        if (tokens.any { normalizeName(it) == coreNorm && coreNorm.isNotEmpty() }) {
            packageScore += SEARCH_TOKEN_MATCH
        }
        val lastSegment = packageName.lowercase().substringAfterLast('.')
        if (lastSegment.isNotEmpty() &&
            (
                normalizeName(lastSegment) == normalizeName(repoName) ||
                    normalizeName(lastSegment) == coreNorm ||
                    normalizeName(lastSegment) == labelNorm
            )
        ) {
            packageScore += SEARCH_LAST_SEGMENT_MATCH
        }
        if (repoTokens.isNotEmpty() && repoTokens.all { it in tokens }) {
            packageScore += SEARCH_FULL_CONTAINMENT_BONUS
        }
        var nameScore = 0.0
        when {
            labelNorm.isNotEmpty() && (labelNorm == normalizeName(repoName) || labelNorm == coreNorm) -> {
                nameScore += SEARCH_EXACT_LABEL_MATCH
            }

            labelNorm.length >= REVERSE_PARTIAL_MIN_LENGTH &&
                coreNorm.isNotEmpty() &&
                (coreNorm.contains(labelNorm) || labelNorm.contains(coreNorm)) -> {
                nameScore += SEARCH_PARTIAL_LABEL_MATCH
            }
        }
        nameScore +=
            when (pinyinMatchKind(appLabel, coreNorm)) {
                PinyinMatch.EXACT -> SEARCH_PINYIN_EXACT
                PinyinMatch.FUZZY -> SEARCH_PINYIN_FUZZY
                PinyinMatch.INITIALS -> SEARCH_PINYIN_INITIALS
                PinyinMatch.NONE -> 0.0
            }
        if (descriptionMentionsApp(repoDescription, appLabel)) {
            nameScore += SEARCH_DESCRIPTION_MATCH
        }
        val versionScore = versionSignal(installedVersionName, latestReleaseTag)
        val signatureScore = if (signatureMatchesRepo) SEARCH_SIGNATURE_MATCH else 0.0
        val assetScore =
            assetSignal(
                appLabel = appLabel,
                packageName = packageName,
                installedVersionName = installedVersionName,
                assetNames = assetNames,
                exactWithVersion = SEARCH_ASSET_EXACT_VERSION,
                exactOnly = SEARCH_ASSET_EXACT,
                pinyinWithVersion = SEARCH_ASSET_PINYIN_VERSION,
                pinyinOnly = SEARCH_ASSET_PINYIN,
            )
        // Match: hard evidence auto-links instead of capping at 0.80.
        // Asset name plus exact version, a known signing fingerprint, or
        // package tail segment equal to the repo with version confirmed are
        // proof-grade; soft name or pinyin signals stay suggestions.
        val lastSegmentMatchesRepo =
            lastSegment.isNotEmpty() &&
                (
                    normalizeName(lastSegment) == normalizeName(repoName) ||
                        normalizeName(lastSegment) == coreNorm
                )
        val strongEvidence =
            signatureMatchesRepo ||
                assetScore >= SEARCH_ASSET_EXACT_VERSION ||
                (lastSegmentMatchesRepo && versionScore > 0.0)
        val rawConfidence =
            baseConfidence + packageScore + nameScore + versionScore + signatureScore + assetScore
        val confidence =
            if (strongEvidence) {
                maxOf(rawConfidence, STRONG_EVIDENCE_CONFIDENCE)
                    .coerceIn(SEARCH_MIN_CONFIDENCE, STRONG_EVIDENCE_MAX)
            } else {
                rawConfidence.coerceIn(SEARCH_MIN_CONFIDENCE, SEARCH_MAX_CONFIDENCE)
            }
        return MatchSignalBreakdown(
            packageScore = packageScore,
            nameScore = nameScore,
            versionScore = versionScore,
            signatureScore = signatureScore,
            confidence = confidence,
            assetScore = assetScore,
            strongEvidence = strongEvidence,
        )
    }

    // Equal numeric cores mean the installed build is that release. An
    // installed version newer than the latest release doubts the pairing,
    // while an older install is just an update waiting and scores nothing.
    fun versionSignal(
        installedVersionName: String?,
        latestReleaseTag: String?,
    ): Double {
        if (installedVersionName.isNullOrBlank() || latestReleaseTag.isNullOrBlank()) return 0.0
        if (VersionMath.numericCoresEqual(installedVersionName, latestReleaseTag)) {
            return SEARCH_VERSION_MATCH
        }
        return if (VersionMath.compareVersions(installedVersionName, latestReleaseTag) > 0) {
            SEARCH_VERSION_NEWER_PENALTY
        } else {
            0.0
        }
    }

    // Strongest asset evidence is the shipped file naming the installed
    // app and its exact version. Package token equality covers Chinese
    // labels whose repo and asset names are English. Pinyin asset names
    // score lower and need the version to count for much.
    private fun assetSignal(
        appLabel: String,
        packageName: String,
        installedVersionName: String?,
        assetNames: List<String>,
        exactWithVersion: Double,
        exactOnly: Double,
        pinyinWithVersion: Double,
        pinyinOnly: Double,
    ): Double {
        if (assetNames.isEmpty()) return 0.0
        val labelNorm = normalizeName(appLabel)
        val tokens = packageTokens(packageName).map { normalizeName(it) }.toSet()
        var best = 0.0
        for (assetName in assetNames) {
            val base = assetBaseNorm(assetName)
            if (base.isEmpty()) continue
            val versionMatches = assetVersionMatches(assetName, installedVersionName)
            val exact = (labelNorm.isNotEmpty() && base == labelNorm) || base in tokens
            val score =
                when {
                    exact && versionMatches -> {
                        exactWithVersion
                    }

                    exact -> {
                        exactOnly
                    }

                    pinyinMatchKind(appLabel, base) == PinyinMatch.EXACT && versionMatches -> {
                        pinyinWithVersion
                    }

                    pinyinMatchKind(appLabel, base) != PinyinMatch.NONE -> {
                        pinyinOnly
                    }

                    else -> {
                        0.0
                    }
                }
            if (score > best) best = score
        }
        return best
    }

    private fun descriptionMentionsApp(
        description: String?,
        appLabel: String,
    ): Boolean {
        val label = normalizeName(appLabel)
        val text = normalizeName(description.orEmpty())
        return label.isNotEmpty() && text.isNotEmpty() && text.contains(label)
    }

    const val REVERSE_CONFIDENT_THRESHOLD = 0.50
    const val REVERSE_CLEAR_MARGIN = 0.10

    private const val REVERSE_OWNER_MATCH = 0.35
    private const val REVERSE_TOKEN_MATCH = 0.40
    private const val REVERSE_EXACT_LABEL_MATCH = 0.50
    private const val REVERSE_FULL_CONTAINMENT_BONUS = 0.10
    private const val REVERSE_DESCRIPTION_MATCH = 0.30
    private const val REVERSE_PARTIAL_LABEL_MATCH = 0.35
    private const val REVERSE_PARTIAL_MIN_LENGTH = 5
    private const val REVERSE_MAX_SCORE = 0.80

    private const val SEARCH_OWNER_MATCH = 0.20
    private const val SEARCH_TOKEN_MATCH = 0.10
    private const val SEARCH_TOKEN_CAP = 0.15
    private const val SEARCH_LAST_SEGMENT_MATCH = 0.10
    private const val SEARCH_FULL_CONTAINMENT_BONUS = 0.05
    private const val SEARCH_EXACT_LABEL_MATCH = 0.10
    private const val SEARCH_DESCRIPTION_MATCH = 0.05
    private const val SEARCH_VERSION_MATCH = 0.10
    private const val SEARCH_VERSION_NEWER_PENALTY = -0.10
    private const val SEARCH_SIGNATURE_MATCH = 0.15
    private const val REVERSE_ASSET_EXACT_VERSION = 0.50
    private const val REVERSE_ASSET_EXACT = 0.35
    private const val REVERSE_ASSET_PINYIN_VERSION = 0.40
    private const val REVERSE_ASSET_PINYIN = 0.20
    private const val REVERSE_PINYIN_EXACT = 0.25
    private const val REVERSE_PINYIN_FUZZY = 0.15
    private const val REVERSE_PINYIN_INITIALS = 0.10
    private const val SEARCH_PARTIAL_LABEL_MATCH = 0.05
    private const val SEARCH_PINYIN_EXACT = 0.05
    private const val SEARCH_PINYIN_FUZZY = 0.03
    private const val SEARCH_PINYIN_INITIALS = 0.02
    private const val SEARCH_ASSET_EXACT_VERSION = 0.15
    private const val SEARCH_ASSET_EXACT = 0.10
    private const val SEARCH_ASSET_PINYIN_VERSION = 0.10
    private const val SEARCH_ASSET_PINYIN = 0.05
    private const val SEARCH_MIN_CONFIDENCE = 0.05
    private const val SEARCH_MAX_CONFIDENCE = 0.80
    private const val STRONG_EVIDENCE_CONFIDENCE = 0.90
    private const val STRONG_EVIDENCE_MAX = 0.95

    private val ASSET_GENERIC_TOKENS =
        setOf(
            "arm64",
            "v8a",
            "armeabi",
            "v7a",
            "x86",
            "x64",
            "universal",
            "release",
            "android",
            "apk",
            "app",
            "stable",
            "beta",
            "alpha",
            "debug",
            "signed",
            "unsigned",
            "free",
            "official",
            "latest",
            "final",
            "build",
            "version",
        )

    private val GENERIC_REPO_PREFIXES =
        setOf("open", "free", "official", "the", "my", "get", "go")

    private val GENERIC_PACKAGE_SEGMENTS =
        setOf("com", "org", "io", "net", "app", "android", "mobile", "github", "gitlab", "gitcode", "atomgit", "gitee")
}
