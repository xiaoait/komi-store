package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.RepositoryReference
import zed.rainxch.core.domain.model.repository.RepositorySource

object RepositoryUrlParser {
    const val GITLAB_HOST = "gitlab.com"
    const val GITCODE_HOST = "gitcode.com"
    const val ATOMGIT_HOST = "atomgit.com"
    const val GITEE_HOST = "gitee.com"

    // Only gitlab.com is recognised as GitLab. A self-hosted GitLab instance is
    // indistinguishable from a Forgejo host by its domain alone, so it still
    // parses as Forgejo unless it is added as a custom forge host.
    fun isGitLabHost(host: String?): Boolean = host?.lowercase() == GITLAB_HOST

    // GitCode and AtomGit are one platform on two domains sharing a backend,
    // so both canonicalise to gitcode.com; one identity per project keeps
    // dedup, caching and stored sourceHost values stable across domains.
    fun isGitCodeHost(host: String?): Boolean = host?.lowercase() == GITCODE_HOST || host?.lowercase() == ATOMGIT_HOST

    fun isGiteeHost(host: String?): Boolean = host?.lowercase() == GITEE_HOST

    private val urlRegex =
        Regex(
            """^(?:https?://)?([^/\s]+)/([^/\s]+)/([^/\s?#]+)(?:[/?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )

    private val knownForgejoHosts =
        setOf(
            "codeberg.org",
            "git.disroot.org",
            "gitea.com",
        )

    fun parse(
        rawUrl: String,
        additionalForgejoHosts: Set<String> = emptySet(),
    ): RepositoryReference? {
        val trimmed = rawUrl.trim().trimEnd('/')
        val match = urlRegex.matchEntire(trimmed) ?: return null
        val host = match.groupValues[1].lowercase()
        val owner = match.groupValues[2]
        val repo = stripGitSuffix(match.groupValues[3])
        if (owner.isEmpty() || repo.isEmpty()) return null

        val userHosts = additionalForgejoHosts.map { it.lowercase().trim() }.toSet()

        val source =
            when {
                host == "github.com" || host == "www.github.com" -> RepositorySource.GitHub
                host == GITLAB_HOST -> RepositorySource.GitLab(host)
                isGitCodeHost(host) -> RepositorySource.GitCode(GITCODE_HOST)
                isGiteeHost(host) -> RepositorySource.Gitee(GITEE_HOST)
                host in knownForgejoHosts -> RepositorySource.Forgejo(host)
                host in userHosts -> RepositorySource.Forgejo(host)
                looksLikeForgejoHost(host) -> RepositorySource.Forgejo(host)
                else -> return null
            }
        return RepositoryReference(source, owner, repo)
    }

    private fun stripGitSuffix(name: String): String =
        if (name.length > 4 && name.regionMatches(name.length - 4, ".git", 0, 4, ignoreCase = true)) {
            name.substring(0, name.length - 4)
        } else {
            name
        }

    private fun looksLikeForgejoHost(host: String): Boolean {
        val lower = host.lowercase()

        return lower.contains("forgejo") ||
            lower.contains("gitea") ||
            lower.startsWith("git.")
    }
}
