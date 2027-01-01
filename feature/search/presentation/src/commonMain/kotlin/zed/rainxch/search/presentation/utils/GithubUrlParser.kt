package zed.rainxch.search.presentation.utils

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import zed.rainxch.core.domain.model.repository.RepositorySource
import zed.rainxch.core.domain.utils.RepositoryUrlParser
import zed.rainxch.search.presentation.model.ParsedGithubLink

private val REPO_URL_CANDIDATE_REGEX =
    Regex(
        """(?<![A-Za-z0-9.-])(?:https?://)?(?:www\.)?[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+/[A-Za-z0-9\-_.]+/[A-Za-z0-9\-_.]+""",
    )

fun parseGithubUrls(
    text: String,
    additionalForgejoHosts: Set<String> = emptySet(),
): ImmutableList<ParsedGithubLink> =
    REPO_URL_CANDIDATE_REGEX
        .findAll(text)
        .mapNotNull { match ->
            RepositoryUrlParser.parse(match.value, additionalForgejoHosts)?.let { reference ->
                ParsedGithubLink(
                    owner = reference.owner,
                    repo = reference.repo,
                    fullUrl = "https://${reference.source.host}/${reference.owner}/${reference.repo}",
                    sourceHost =
                        when (val source = reference.source) {
                            RepositorySource.GitHub -> null
                            is RepositorySource.Forgejo -> source.host
                            is RepositorySource.GitLab -> source.host
                            is RepositorySource.GitCode -> source.host
                            is RepositorySource.Gitee -> source.host
                        },
                )
            }
        }.distinctBy { "${it.sourceHost ?: "github.com"}/${it.owner}/${it.repo}" }
        .toImmutableList()

fun isEntirelyGithubUrls(
    text: String,
    additionalForgejoHosts: Set<String> = emptySet(),
): Boolean {
    val candidates = REPO_URL_CANDIDATE_REGEX.findAll(text).toList()
    if (candidates.isEmpty()) return false
    if (candidates.any { RepositoryUrlParser.parse(it.value, additionalForgejoHosts) == null }) {
        return false
    }
    val stripped =
        text
            .replace(REPO_URL_CANDIDATE_REGEX, "")
            .replace(Regex("""[\s,;]+"""), "")
    return stripped.isEmpty()
}
