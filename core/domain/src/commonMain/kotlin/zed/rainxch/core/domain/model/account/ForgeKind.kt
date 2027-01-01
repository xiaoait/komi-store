package zed.rainxch.core.domain.model.account

enum class ForgeKind(
    val tokenHost: String,
    val displayName: String,
    val tokenCreationUrl: String,
    val tokenTermNoun: String,
) {
    GITHUB(
        tokenHost = "github.com",
        displayName = "GitHub",
        tokenCreationUrl =
            "https://github.com/settings/tokens/new" +
                "?scopes=repo,read:user&description=GitHub%20Store",
        tokenTermNoun = "Personal access token",
    ),
    CODEBERG(
        tokenHost = "codeberg.org",
        displayName = "Codeberg",
        tokenCreationUrl = "https://codeberg.org/user/settings/applications",
        tokenTermNoun = "Access token",
    ),
    GITLAB(
        tokenHost = "gitlab.com",
        displayName = "GitLab",
        tokenCreationUrl = "https://gitlab.com/-/user_settings/personal_access_tokens",
        tokenTermNoun = "Personal access token",
    ),

    // Display name is AtomGit per user preference; canonical host stays
    // gitcode.com because AtomGit and GitCode share one backend and stored
    // links, favourites and tokens key on that host. Three guessed token
    // paths 404 in-app (gitcode.com/-/profile/personal_access_tokens,
    // atomgit.com/-/profile/personal_access_tokens and
    // atomgit.com/-/settings/tokens, all user-verified while logged in);
    // the singular setting/token-classic path below is user-verified live.
    GITCODE(
        tokenHost = "gitcode.com",
        displayName = "AtomGit",
        tokenCreationUrl = "https://atomgit.com/setting/token-classic",
        tokenTermNoun = "Personal access token",
    ),
    GITEE(
        tokenHost = "gitee.com",
        displayName = "Gitee",
        tokenCreationUrl = "https://gitee.com/profile/personal_access_tokens",
        tokenTermNoun = "Personal access token",
    ),
    ;

    companion object {
        fun fromHost(host: String): ForgeKind? = entries.firstOrNull { it.tokenHost == host }
    }
}
