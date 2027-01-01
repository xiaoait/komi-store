package zed.rainxch.core.domain.model.repository

sealed interface RepositorySource {
    val host: String

    data object GitHub : RepositorySource {
        override val host: String = "github.com"
    }

    data class Forgejo(
        override val host: String,
    ) : RepositorySource

    data class GitLab(
        override val host: String,
    ) : RepositorySource

    data class GitCode(
        override val host: String,
    ) : RepositorySource

    data class Gitee(
        override val host: String,
    ) : RepositorySource
}
