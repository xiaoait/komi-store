package zed.rainxch.core.domain.system

enum class RepoMatchSource {
    MANIFEST,
    SEARCH,
    FINGERPRINT,
    MANUAL,
    FORGEJO_SEARCH,
    GITHUB_SEARCH,
    GITLAB_SEARCH,
    GITCODE_SEARCH,
    GITEE_SEARCH,
    STARRED,
}
