package zed.rainxch.core.domain.model.account.github

// Last tapped card, so detail paints its header from on-screen data
// instead of a spinner while the repository request is in flight.
object RepoSeedCache {
    private var seed: GithubRepoSummary? = null

    fun put(summary: GithubRepoSummary) {
        seed = summary
    }

    fun get(
        repositoryId: Long,
        owner: String,
        repo: String,
        sourceHost: String?,
    ): GithubRepoSummary? {
        val current = seed ?: return null
        val idMatches = repositoryId > 0 && current.id == repositoryId
        val nameMatches =
            owner.isNotEmpty() &&
                repo.isNotEmpty() &&
                current.owner.login.equals(owner, ignoreCase = true) &&
                current.name.equals(repo, ignoreCase = true) &&
                (sourceHost == null || current.sourceHost == sourceHost)
        return if (idMatches || nameMatches) current else null
    }
}
