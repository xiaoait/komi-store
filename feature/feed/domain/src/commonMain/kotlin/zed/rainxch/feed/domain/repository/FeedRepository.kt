package zed.rainxch.feed.domain.repository

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.feed.domain.model.FeedPage

interface FeedRepository {
    suspend fun getFeed(
        platform: DiscoveryPlatform,
        page: Int,
        forceRefresh: Boolean = false,
    ): Result<FeedPage>

    // Verified GitLab apps to interleave into the feed. Best effort: any
    // failure returns an empty list so the feed itself never breaks.
    suspend fun getGitlabMixins(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean = false,
    ): List<GithubRepoSummary>
}
