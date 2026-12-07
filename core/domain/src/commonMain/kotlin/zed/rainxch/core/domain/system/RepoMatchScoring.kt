package zed.rainxch.core.domain.system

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

    fun normalizeName(value: String): String = value.lowercase().filter { it != '-' && it != '_' && it != ' ' }

    fun normalizeOwner(value: String): String = value.lowercase().filter { it != '-' && it != '_' }

    fun scoreAppForRepo(
        appLabel: String,
        packageName: String,
        repoOwner: String,
        repoName: String,
    ): Double {
        val ownerHint = packageOwnerHint(packageName)
        val tokens = packageTokens(packageName)
        val repoTokens =
            repoName
                .lowercase()
                .split('-', '_')
                .filter { it.isNotEmpty() && it !in GENERIC_PACKAGE_SEGMENTS }
        if (ownerHint == null && tokens.isEmpty() && repoTokens.isEmpty()) return 0.0
        var score = 0.0
        if (ownerHint != null && normalizeOwner(ownerHint) == normalizeOwner(repoOwner)) {
            score += REVERSE_OWNER_MATCH
        }
        val matchedTokens = repoTokens.count { it in tokens }
        if (matchedTokens > 0) {
            score += (matchedTokens * REVERSE_TOKEN_MATCH).coerceAtMost(REVERSE_TOKEN_CAP)
        }
        if (appLabel.isNotEmpty() && normalizeName(repoName) == normalizeName(appLabel)) {
            score += REVERSE_EXACT_LABEL_MATCH
        }
        val contained =
            (repoTokens.isNotEmpty() && repoTokens.all { it in tokens }) ||
                (tokens.isNotEmpty() && tokens.all { it in repoTokens })
        if (contained) {
            score += REVERSE_FULL_CONTAINMENT_BONUS
        }
        return score.coerceAtMost(REVERSE_MAX_SCORE)
    }

    const val REVERSE_CONFIDENT_THRESHOLD = 0.50
    const val REVERSE_CLEAR_MARGIN = 0.10

    private const val REVERSE_OWNER_MATCH = 0.35
    private const val REVERSE_TOKEN_MATCH = 0.20
    private const val REVERSE_TOKEN_CAP = 0.40
    private const val REVERSE_EXACT_LABEL_MATCH = 0.50
    private const val REVERSE_FULL_CONTAINMENT_BONUS = 0.10
    private const val REVERSE_MAX_SCORE = 0.80

    private val GENERIC_PACKAGE_SEGMENTS =
        setOf("com", "org", "io", "net", "app", "android", "mobile", "github", "gitlab")
}
