package zed.rainxch.domain.model

sealed interface SearchSource {
    data object GitHub : SearchSource

    data object GitLab : SearchSource

    data object GitCode : SearchSource

    data object Gitee : SearchSource

    data class Forgejo(
        val host: String,
    ) : SearchSource

    companion object {
        val Codeberg: SearchSource = Forgejo("codeberg.org")
    }
}
