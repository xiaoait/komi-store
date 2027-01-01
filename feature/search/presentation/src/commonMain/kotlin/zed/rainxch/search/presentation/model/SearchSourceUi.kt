package zed.rainxch.search.presentation.model

sealed interface SearchSourceUi {
    val label: String

    // Explore (fetch more) exists only for sources with a repository explore
    // endpoint. Codeberg and custom Forgejo hosts have none, so the button
    // must stay hidden there instead of falling back to GitHub results.
    val supportsExplore: Boolean
        get() = true

    data object GitHub : SearchSourceUi {
        override val label = "GitHub"
    }

    data object GitLab : SearchSourceUi {
        override val label = "GitLab"
    }

    // Display name is AtomGit; identity stays gitcode.com because AtomGit
    // and GitCode share one backend and stored data keys on that host.
    data object GitCode : SearchSourceUi {
        override val label = "AtomGit"
    }

    data object Gitee : SearchSourceUi {
        override val label = "Gitee"
    }

    data object Codeberg : SearchSourceUi {
        override val label = "Codeberg"
        override val supportsExplore = false
    }

    data class CustomForge(
        val host: String,
    ) : SearchSourceUi {
        override val label: String = host
        override val supportsExplore = false
    }
}
