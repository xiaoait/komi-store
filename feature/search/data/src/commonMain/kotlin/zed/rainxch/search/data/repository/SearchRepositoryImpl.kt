package zed.rainxch.search.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.SEARCH_RESULTS
import zed.rainxch.core.data.dto.GitCodeProjectNetwork
import zed.rainxch.core.data.dto.GitLabProjectNetwork
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.dto.GithubRepoSearchResponse
import zed.rainxch.core.data.mappers.hasGitCodeOwnerRepoPath
import zed.rainxch.core.data.mappers.isGitCodeCodeRepo
import zed.rainxch.core.data.mappers.isGitCodeMirror
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.domain.model.ExploreResult
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder
import zed.rainxch.domain.repository.SearchRepository
import zed.rainxch.search.data.dto.GithubReleaseNetworkModel
import zed.rainxch.search.data.utils.LruCache

class SearchRepositoryImpl(
    private val clientProvider: GitHubClientProvider,
    private val backendApiClient: BackendApiClient,
    private val cacheManager: CacheManager,
    private val forgejoClientRegistry: zed.rainxch.core.data.network.ForgejoClientRegistry,
    private val gitlabClientRegistry: zed.rainxch.core.data.network.GitLabClientRegistry,
    private val gitcodeClientRegistry: zed.rainxch.core.data.network.GitCodeClientRegistry,
    private val giteeClientRegistry: zed.rainxch.core.data.network.GiteeClientRegistry,
    private val tokenStore: zed.rainxch.core.data.data_source.TokenStore,
) : SearchRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val releaseCheckCache = LruCache<String, GithubRepoSummary>(maxSize = 500)
    private val cacheMutex = Mutex()

    companion object {
        private const val PER_PAGE = 100
        private const val GITLAB_SEARCH_PAGE_SIZE = 20
        private const val GITLAB_VERIFY_PAGE_SIZE = 10
        private const val VERIFY_CONCURRENCY = 15
        private const val PER_CHECK_TIMEOUT_MS = 2000L
        private const val GITLAB_PER_CHECK_TIMEOUT_MS = 5000L
        private const val GITLAB_SEARCH_TIMEOUT_MS = 20000L
        private const val GITCODE_VERIFY_PAGE_SIZE = 10

        // Anonymous GitCode release calls share one robot quota, so a
        // page verifies at most this many native candidates. The rest
        // still show through the unverified fallback when needed.
        private const val GITCODE_VERIFY_MAX_CANDIDATES = 5
        private const val GITCODE_PER_CHECK_TIMEOUT_MS = 5000L
        private const val GITCODE_SEARCH_TIMEOUT_MS = 20000L
        private const val GITEE_VERIFY_PAGE_SIZE = 10
        private const val GITEE_PER_CHECK_TIMEOUT_MS = 5000L
        private const val GITEE_SEARCH_TIMEOUT_MS = 20000L
        private const val MAX_AUTO_SKIP_PAGES = 3
        private const val MAX_EXPLORE_EMPTY_PAGES = 5
        private const val BACKEND_PAGE_SIZE = 20
    }

    private fun searchCacheKey(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
        source: zed.rainxch.domain.model.SearchSource,
    ): String {
        val queryHash =
            query
                .trim()
                .lowercase()
                .hashCode()
                .toUInt()
                .toString(16)
        val sourceKey =
            when (source) {
                zed.rainxch.domain.model.SearchSource.GitHub -> "github"
                zed.rainxch.domain.model.SearchSource.GitLab -> "gitlab"
                zed.rainxch.domain.model.SearchSource.GitCode -> "gitcode"
                zed.rainxch.domain.model.SearchSource.Gitee -> "gitee"
                is zed.rainxch.domain.model.SearchSource.Forgejo -> "forgejo:${source.host}"
            }
        // Key version v2: pre-1.9.4.43 builds cached failure-derived empty
        // results, and those entries survive upgrade in CacheManager until
        // TTL expiry. Bumping the segment orphans every old entry at once.
        return "search:v2:$queryHash:${platform.name}:${language.name}:${sortBy.name}:${sortOrder.name}:page$page:$sourceKey"
    }

    override fun searchRepositories(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
        source: zed.rainxch.domain.model.SearchSource,
    ): Flow<PaginatedDiscoveryRepositories> =
        channelFlow {
            if (source is zed.rainxch.domain.model.SearchSource.Forgejo) {
                forgejoSearch(source.host, query, page)
                return@channelFlow
            }

            val cacheKey = searchCacheKey(query, platform, language, sortBy, sortOrder, page, source)

            val privateMatches =
                if (page == 1 && query.isNotBlank() &&
                    source !is zed.rainxch.domain.model.SearchSource.GitLab &&
                    source !is zed.rainxch.domain.model.SearchSource.GitCode &&
                    source !is zed.rainxch.domain.model.SearchSource.Gitee
                ) {
                    searchPrivateRepos(query, platform, language)
                } else {
                    emptyList()
                }

            val cached = cacheManager.get<PaginatedDiscoveryRepositories>(cacheKey)
            if (cached != null) {
                send(cached.prepend(privateMatches))
                return@channelFlow
            }

            if (source is zed.rainxch.domain.model.SearchSource.GitLab) {
                val gitlab =
                    fallbackGitlabSearch(query, platform, page)
                        ?: PaginatedDiscoveryRepositories(
                            repos = emptyList(),
                            hasMore = false,
                            nextPageIndex = page + 1,
                            totalCount = null,
                        )
                // Empty results are never cached. A null fallback means the
                // search failed or was skipped, and a verified-empty page can
                // come from transient release checks, so caching either one
                // would poison this query and source for the cache TTL.
                if (gitlab.repos.isNotEmpty()) {
                    cacheManager.put(cacheKey, gitlab, SEARCH_RESULTS)
                } else {
                    Logger.d { "GitLab: empty search result for '$query' page $page not cached" }
                }
                send(gitlab)
                return@channelFlow
            }

            if (source is zed.rainxch.domain.model.SearchSource.GitCode) {
                val gitcode =
                    fallbackGitcodeSearch(query, platform, page)
                        ?: PaginatedDiscoveryRepositories(
                            repos = emptyList(),
                            hasMore = false,
                            nextPageIndex = page + 1,
                            totalCount = null,
                        )
                // Empty results are never cached. A null fallback means the
                // search failed or was skipped, and a verified-empty page can
                // come from transient release checks, so caching either one
                // would poison this query and source for the cache TTL.
                if (gitcode.repos.isNotEmpty()) {
                    cacheManager.put(cacheKey, gitcode, SEARCH_RESULTS)
                } else {
                    Logger.d { "GitCode: empty search result for '$query' page $page not cached" }
                }
                send(gitcode)
                return@channelFlow
            }

            if (source is zed.rainxch.domain.model.SearchSource.Gitee) {
                val gitee =
                    fallbackGiteeSearch(query, platform, page)
                        ?: PaginatedDiscoveryRepositories(
                            repos = emptyList(),
                            hasMore = false,
                            nextPageIndex = page + 1,
                            totalCount = null,
                        )
                // Empty results are never cached. A null fallback means the
                // search failed or was skipped, and a verified-empty page can
                // come from transient release checks, so caching either one
                // would poison this query and source for the cache TTL.
                if (gitee.repos.isNotEmpty()) {
                    cacheManager.put(cacheKey, gitee, SEARCH_RESULTS)
                } else {
                    Logger.d { "Gitee: empty search result for '$query' page $page not cached" }
                }
                send(gitee)
                return@channelFlow
            }

            // The backend index can list a GitLab repo under a github.com URL with
            // no source signal, which mislabels its card as GitHub. One light GitLab
            // project search (no release verification) runs alongside the backend
            // search so matching hits can be relabelled; it fails open.
            val (backendResult, gitlabProjects) =
                coroutineScope {
                    val backendDeferred = async { tryBackendSearch(query, platform, sortBy, page) }
                    val gitlabDeferred =
                        async {
                            if (page == 1) lightGitlabProjectSearch(query) else emptyList()
                        }
                    backendDeferred.await() to gitlabDeferred.await()
                }
            // The backend answers non-relevance sorts from a different index that
            // can come back empty for queries the fallbacks still match, so an
            // empty first page falls through to the fallbacks instead of ending
            // the search with zero results.
            if (backendResult != null && !(page == 1 && backendResult.repos.isEmpty())) {
                val relabelled = relabelGitlabRepos(backendResult, gitlabProjects)
                cacheManager.put(cacheKey, relabelled, SEARCH_RESULTS)
                send(relabelled.prepend(privateMatches))
                return@channelFlow
            }

            var githubRateLimit: Throwable? = null
            val merged =
                coroutineScope {
                    val githubDeferred =
                        async {
                            try {
                                fallbackGithubSearch(query, platform, language, sortBy, sortOrder, page)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: RateLimitException) {
                                githubRateLimit = e
                                null
                            } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                                githubRateLimit = e
                                null
                            }
                        }
                    val gitlabDeferred = async { fallbackGitlabSearch(query, platform, page) }
                    val gitcodeDeferred = async { fallbackGitcodeSearch(query, platform, page) }
                    val giteeDeferred = async { fallbackGiteeSearch(query, platform, page) }
                    mergeFallbackResults(
                        githubDeferred.await(),
                        gitlabDeferred.await(),
                        gitcodeDeferred.await(),
                        giteeDeferred.await(),
                        page,
                    )
                }
            // Other forges answered, so a GitHub rate limit alone does not
            // fail the search. An empty merge with a rate limit behind it
            // is throttling, not "no results", and must say so.
            if (merged.repos.isEmpty()) {
                githubRateLimit?.let { throw it }
            }
            // Same invariant as the single-source branches: an empty merge
            // can mean every fallback failed, so it is never cached and a
            // re-search retries instead of replaying the failure.
            if (merged.repos.isNotEmpty()) {
                cacheManager.put(cacheKey, merged, SEARCH_RESULTS)
            } else {
                Logger.d { "Search: empty merged result for '$query' page $page not cached" }
            }
            send(merged.prepend(privateMatches))
        }.flowOn(Dispatchers.IO)

    private suspend fun isSignedIn(): Boolean =
        try {
            tokenStore.currentToken()?.accessToken?.isNotBlank() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun searchPrivateRepos(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
    ): List<GithubRepoSummary> {
        if (!isSignedIn()) return emptyList()

        val safeQuery = query.trim().replace("\"", "")
        val q =
            buildString {
                append("\"$safeQuery\" in:name,description fork:true is:private")
                if (language != ProgrammingLanguage.All && language.queryValue != null) {
                    append(" language:${language.queryValue}")
                }
            }

        return try {
            val response =
                httpClient
                    .executeRequest<GithubRepoSearchResponse> {
                        get("/search/repositories") {
                            parameter("q", q)
                            parameter("per_page", 20)
                        }
                    }.getOrNull() ?: return emptyList()

            val privateItems = response.items.filter { it.private }
            if (platform == DiscoveryPlatform.All) {
                privateItems.map { it.toSummary() }
            } else {
                verifyBatch(privateItems, platform)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun PaginatedDiscoveryRepositories.prepend(extra: List<GithubRepoSummary>): PaginatedDiscoveryRepositories {
        if (extra.isEmpty()) return this
        val existingIds = repos.mapTo(mutableSetOf()) { it.id }
        val deduped = extra.filter { it.id !in existingIds }
        if (deduped.isEmpty()) return this
        return copy(
            repos = deduped + repos,
            totalCount = totalCount?.plus(deduped.size),
        )
    }

    private suspend fun kotlinx.coroutines.channels.ProducerScope<PaginatedDiscoveryRepositories>.forgejoSearch(
        host: String,
        query: String,
        page: Int,
    ) {
        val client = forgejoClientRegistry.clientFor(host)
        // Codeberg throttles site-wide search with 429. Throw so the UI
        // shows a throttling message instead of empty results.
        val repos =
            client
                .searchRepositories(query = query, page = page, limit = PER_PAGE)
                .getOrElse { error ->
                    Logger.w { "Forgejo: search on $host failed: ${error.message}" }
                    throw error
                }.data
        val summaries =
            repos.map { repo ->
                GithubRepoSummary(
                    id =
                        zed.rainxch.core.domain.utils.RepoIdCodec
                            .encode(host, repo.id),
                    name = repo.name,
                    fullName = repo.fullName ?: "${repo.owner.login}/${repo.name}",
                    owner =
                        GithubUser(
                            id = repo.owner.id,
                            login = repo.owner.login,
                            avatarUrl = repo.owner.avatarUrl,
                            htmlUrl = repo.owner.htmlUrl,
                        ),
                    description = repo.description,
                    defaultBranch = repo.defaultBranch ?: "main",
                    htmlUrl = repo.htmlUrl,
                    stargazersCount = repo.starsCount,
                    forksCount = repo.forksCount,
                    language = repo.language,
                    topics = null,
                    releasesUrl = "${repo.htmlUrl}/releases",
                    updatedAt = repo.updatedAt ?: "",
                    isFork = false,
                    sourceHost = host,
                )
            }
        send(
            PaginatedDiscoveryRepositories(
                repos = summaries,
                hasMore = repos.size >= PER_PAGE,
                nextPageIndex = page + 1,
                totalCount = null,
                passthroughAttempted = false,
            ),
        )
    }

    private suspend fun tryBackendSearch(
        query: String,
        platform: DiscoveryPlatform,
        sortBy: SortBy,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        if (query.isBlank()) return null

        if (sortBy == SortBy.MostForks) return null

        val platformSlug =
            when (platform) {
                DiscoveryPlatform.Android -> "android"
                DiscoveryPlatform.Windows -> "windows"
                DiscoveryPlatform.Macos -> "macos"
                DiscoveryPlatform.Linux -> "linux"
                DiscoveryPlatform.Ios -> return null
                DiscoveryPlatform.All -> null
            }

        val sort =
            when (sortBy) {
                SortBy.MostStars -> "stars"
                SortBy.BestMatch -> "relevance"
                SortBy.RecentlyUpdated -> "updated"
                SortBy.RecentlyReleased -> "releases"
                SortBy.MostForks -> null
            }

        val signedIn = isSignedIn()
        val offset = (page - 1) * BACKEND_PAGE_SIZE
        val result =
            backendApiClient.search(
                query = query,
                platform = platformSlug,
                sort = sort,
                limit = BACKEND_PAGE_SIZE,
                offset = offset,
            )

        return result.fold(
            onSuccess = { searchResponse ->
                val repos = searchResponse.items.map { it.toSummary(platform) }
                val hasMore = offset + repos.size < searchResponse.totalHits
                PaginatedDiscoveryRepositories(
                    repos = repos,
                    hasMore = hasMore,
                    nextPageIndex = page + 1,
                    totalCount = searchResponse.totalHits,
                    passthroughAttempted = searchResponse.passthroughAttempted,
                )
            },
            onFailure = { e ->

                if (!shouldFallbackToGithubOrRethrow(e, signedIn)) {
                    throw e
                }
                null
            },
        )
    }

    private suspend fun fallbackGithubSearch(
        query: String,
        platform: DiscoveryPlatform,
        language: ProgrammingLanguage,
        sortBy: SortBy,
        sortOrder: SortOrder,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        val searchQuery = buildSearchQuery(query, language)
        val sort = sortBy.toGithubSortParam()
        val order = sortOrder.toGithubParam()

        try {
            var currentPage = page
            var pagesSkipped = 0

            while (pagesSkipped <= MAX_AUTO_SKIP_PAGES) {
                currentCoroutineContext().ensureActive()

                val response =
                    httpClient
                        .executeRequest<GithubRepoSearchResponse> {
                            get("/search/repositories") {
                                parameter("q", searchQuery)
                                parameter("per_page", PER_PAGE)
                                parameter("page", currentPage)
                                if (sort != null) {
                                    parameter("sort", sort)
                                    parameter("order", order)
                                }
                            }
                        }.getOrThrow()

                val total = response.totalCount
                val baseHasMore =
                    (currentPage * PER_PAGE) < total && response.items.isNotEmpty()

                if (response.items.isEmpty()) {
                    return null
                }

                val verified = verifyBatch(response.items, platform)

                if (verified.isNotEmpty()) {
                    return PaginatedDiscoveryRepositories(
                        repos = verified,
                        hasMore = baseHasMore,
                        nextPageIndex = currentPage + 1,
                        totalCount = total,
                    )
                }

                if (!baseHasMore) {
                    return null
                }

                currentPage++
                pagesSkipped++
            }

            return null
        } catch (e: RateLimitException) {
            throw e
        } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
    }

    private fun mergeFallbackResults(
        github: PaginatedDiscoveryRepositories?,
        gitlab: PaginatedDiscoveryRepositories?,
        gitcode: PaginatedDiscoveryRepositories?,
        gitee: PaginatedDiscoveryRepositories?,
        page: Int,
    ): PaginatedDiscoveryRepositories {
        if (github == null && gitlab == null && gitcode == null && gitee == null) {
            return PaginatedDiscoveryRepositories(
                repos = emptyList(),
                hasMore = false,
                nextPageIndex = page + 1,
                totalCount = null,
            )
        }
        // Merge order is GitHub, then GitLab, then GitCode, then Gitee,
        // deduped by the encoded repo id so one project never appears under
        // two labels. Sorting happens upstream and never drops a source.
        val githubRepos = github?.repos.orEmpty()
        val seenIds = githubRepos.mapTo(mutableSetOf()) { it.id }
        val gitlabRepos = gitlab?.repos.orEmpty().filter { seenIds.add(it.id) }
        val gitcodeRepos = gitcode?.repos.orEmpty().filter { seenIds.add(it.id) }
        val giteeRepos = gitee?.repos.orEmpty().filter { seenIds.add(it.id) }
        val githubTotal = github?.totalCount
        val extraCount = gitlabRepos.size + gitcodeRepos.size + giteeRepos.size
        val totalCount =
            when {
                githubTotal != null -> githubTotal + extraCount
                extraCount > 0 -> extraCount
                else -> null
            }
        Logger.d {
            "Gitee: fallback merge github=${githubRepos.size} " +
                "gitlab=${gitlabRepos.size} gitcode=${gitcodeRepos.size} " +
                "gitee=${giteeRepos.size}"
        }
        return PaginatedDiscoveryRepositories(
            repos = githubRepos + gitlabRepos + gitcodeRepos + giteeRepos,
            hasMore =
                github?.hasMore == true || gitlab?.hasMore == true ||
                    gitcode?.hasMore == true || gitee?.hasMore == true,
            nextPageIndex =
                maxOf(
                    github?.nextPageIndex ?: page,
                    gitlab?.nextPageIndex ?: page,
                    gitcode?.nextPageIndex ?: page,
                    gitee?.nextPageIndex ?: page,
                ),
            totalCount = totalCount,
        )
    }

    // GitLab runs alongside the GitHub fallback and the results merge. Pages
    // stay small: each candidate costs one releases call to verify, and on a
    // slow path to gitlab.com a 20-candidate page takes noticeably longer to
    // come back than a 10-candidate one. The anonymous limit is 60 calls an
    // hour, so page-skipping like the GitHub fallback is not an option either.
    private suspend fun fallbackGitlabSearch(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        try {
            currentCoroutineContext().ensureActive()
            val client = gitlabClientRegistry.clientFor(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST)
            // Null means the search failed and must not be cached by the
            // caller. A successful empty page is a genuine empty result.
            val searchResult =
                withTimeoutOrNull(GITLAB_SEARCH_TIMEOUT_MS) {
                    client.searchRepositories(
                        query = query.trim(),
                        page = page,
                        perPage = GITLAB_VERIFY_PAGE_SIZE,
                    )
                }
            if (searchResult == null) {
                Logger.w { "GitLab: search '$query' page $page timed out" }
                return null
            }
            val projects =
                searchResult.getOrElse { error ->
                    Logger.w { "GitLab: search '$query' page $page failed: ${error.message}" }
                    return null
                }
            if (projects.isEmpty()) {
                return PaginatedDiscoveryRepositories(
                    repos = emptyList(),
                    hasMore = false,
                    nextPageIndex = page + 1,
                    totalCount = null,
                )
            }
            val verified = verifyGitlabBatch(projects, platform)
            // Verification needs one releases call per candidate. When the
            // whole batch fails on a bad network path, showing the
            // unverified candidates beats an empty page that looks like
            // the platform has nothing.
            val repos =
                if (verified.isEmpty()) {
                    Logger.w {
                        "GitLab: search '$query' page $page verify all failed, " +
                            "showing unverified ${projects.size}"
                    }
                    projects.map {
                        it.toSummary(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST)
                    }
                } else {
                    verified
                }
            return PaginatedDiscoveryRepositories(
                repos = repos,
                hasMore = projects.size >= GITLAB_VERIFY_PAGE_SIZE,
                nextPageIndex = page + 1,
                totalCount = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
    }

    // GitCode runs alongside the GitHub and GitLab fallbacks, never as a
    // last resort. Raw pages are mostly GitHub mirrors, so filtering runs
    // before release verification and hasMore follows the raw page size.
    private suspend fun fallbackGitcodeSearch(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        try {
            currentCoroutineContext().ensureActive()
            val client =
                gitcodeClientRegistry.clientFor(
                    zed.rainxch.core.domain.utils.RepositoryUrlParser.GITCODE_HOST,
                )
            // Null means the search failed and must not be cached by the
            // caller. A successful empty page is a genuine empty result.
            val searchResult =
                withTimeoutOrNull(GITCODE_SEARCH_TIMEOUT_MS) {
                    client.searchRepositories(
                        query = query.trim(),
                        page = page,
                        perPage = GITCODE_VERIFY_PAGE_SIZE,
                    )
                }
            if (searchResult == null) {
                Logger.w { "GitCode: search '$query' page $page timed out" }
                return null
            }
            val projects =
                searchResult.getOrElse { error ->
                    Logger.w { "GitCode: search '$query' page $page failed: ${error.message}" }
                    return null
                }
            if (projects.isEmpty()) {
                Logger.d { "GitCode: search '$query' page $page returned no raw results" }
                return PaginatedDiscoveryRepositories(
                    repos = emptyList(),
                    hasMore = false,
                    nextPageIndex = page + 1,
                    totalCount = null,
                )
            }
            val native =
                projects.filter {
                    !it.isGitCodeMirror() && it.isGitCodeCodeRepo() && it.hasGitCodeOwnerRepoPath()
                }
            val verified = verifyGitcodeBatch(native.take(GITCODE_VERIFY_MAX_CANDIDATES), platform)
            Logger.d {
                "GitCode: search '$query' page $page raw=${projects.size} " +
                    "native=${native.size} verified=${verified.size}"
            }
            // Same invariant as GitLab: candidates exist but verification
            // filtered every one out, most likely a bad network path to
            // the releases endpoint. Show unverified native candidates
            // instead of an empty page. Genuine empty (no native) and
            // Gitee token gating stay untouched.
            val repos =
                if (verified.isEmpty() && native.isNotEmpty()) {
                    Logger.w {
                        "GitCode: search '$query' page $page verify all failed, " +
                            "showing unverified ${native.size}"
                    }
                    native.map {
                        it.toSummary(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITCODE_HOST)
                    }
                } else {
                    verified
                }
            return PaginatedDiscoveryRepositories(
                repos = repos,
                hasMore = projects.size >= GITCODE_VERIFY_PAGE_SIZE,
                nextPageIndex = page + 1,
                totalCount = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w { "GitCode: search '$query' page $page failed: ${e.message}" }
            return null
        }
    }

    // Gitee runs alongside the other fallbacks, never as a last resort. The
    // search index is anonymous, but releases stay hidden without a token,
    // so verification cannot run and the source contributes nothing until a
    // token is stored. Hits whose url carries no owner and repo path are
    // dropped by the mapper before verification.
    private suspend fun fallbackGiteeSearch(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): PaginatedDiscoveryRepositories? {
        try {
            currentCoroutineContext().ensureActive()
            val client =
                giteeClientRegistry.clientFor(
                    zed.rainxch.core.domain.utils.RepositoryUrlParser.GITEE_HOST,
                )
            if (!client.hasToken()) {
                Logger.d {
                    "Gitee: search '$query' page $page skipped, no token stored " +
                        "and releases are hidden anonymously"
                }
                return null
            }
            // Null means the search failed or was skipped and must not be
            // cached by the caller, so storing a token takes effect at once.
            // A successful empty page is a genuine empty result.
            val searchResult =
                withTimeoutOrNull(GITEE_SEARCH_TIMEOUT_MS) {
                    client.searchRepositories(
                        query = query.trim(),
                        page = page,
                        perPage = GITEE_VERIFY_PAGE_SIZE,
                    )
                }
            if (searchResult == null) {
                Logger.w { "Gitee: search '$query' page $page timed out" }
                return null
            }
            val hits =
                searchResult.getOrElse { error ->
                    Logger.w { "Gitee: search '$query' page $page failed: ${error.message}" }
                    return null
                }
            if (hits.isEmpty()) {
                Logger.d { "Gitee: search '$query' page $page returned no raw results" }
                return PaginatedDiscoveryRepositories(
                    repos = emptyList(),
                    hasMore = false,
                    nextPageIndex = page + 1,
                    totalCount = null,
                )
            }
            val summaries =
                hits.mapNotNull {
                    it.toSummary(
                        zed.rainxch.core.domain.utils.RepositoryUrlParser.GITEE_HOST,
                    )
                }
            val verified = verifyGiteeBatch(summaries, platform)
            Logger.d {
                "Gitee: search '$query' page $page raw=${hits.size} " +
                    "mapped=${summaries.size} verified=${verified.size}"
            }
            return PaginatedDiscoveryRepositories(
                repos = verified,
                hasMore = hits.size >= GITEE_VERIFY_PAGE_SIZE,
                nextPageIndex = page + 1,
                totalCount = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w { "Gitee: search '$query' page $page failed: ${e.message}" }
            return null
        }
    }

    // One GitLab project search with no release verification, used only to
    // relabel backend hits that GitLab also hosts. With a stored token this is
    // the full-text search, so an exact-name match ranks at the top; anonymous
    // it is the substring listing, so only well-starred projects surface.
    private suspend fun lightGitlabProjectSearch(query: String): List<GitLabProjectNetwork> =
        try {
            currentCoroutineContext().ensureActive()
            val client = gitlabClientRegistry.clientFor(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST)
            client
                .searchRepositories(query = query.trim(), page = 1, perPage = GITLAB_SEARCH_PAGE_SIZE)
                .getOrNull()
                .orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

    // Backend hits whose owner/name GitLab also hosts are GitLab repos the
    // backend index mislabels as GitHub. Relabel them so their cards read
    // GitLab and open on the GitLab path. Anything unmatched is left alone.
    private fun relabelGitlabRepos(
        result: PaginatedDiscoveryRepositories,
        gitlabProjects: List<GitLabProjectNetwork>,
    ): PaginatedDiscoveryRepositories {
        if (gitlabProjects.isEmpty()) return result
        val byFullName = gitlabProjects.associateBy { it.pathWithNamespace.lowercase() }
        var changed = false
        val repos =
            result.repos.map { repo ->
                val project = byFullName[repo.fullName.lowercase()] ?: return@map repo
                changed = true
                repo.copy(
                    htmlUrl = project.webUrl,
                    releasesUrl = "${project.webUrl}/-/releases",
                    owner =
                        repo.owner.copy(
                            htmlUrl = "https://gitlab.com/${repo.owner.login}",
                        ),
                    sourceHost = zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST,
                )
            }
        return if (changed) result.copy(repos = repos) else result
    }

    private suspend fun verifyBatch(
        items: List<GithubRepoNetworkModel>,
        searchPlatform: DiscoveryPlatform,
    ): List<GithubRepoSummary> {
        // Anonymous GitHub core quota is 60 calls an hour. The first
        // rate-limit answer trips the breaker and stops checks that have
        // not started, instead of burning the rest of the page.
        val rateLimited =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val semaphore = Semaphore(VERIFY_CONCURRENCY)

        val deferredChecks =
            coroutineScope {
                items.map { repo ->
                    async {
                        try {
                            semaphore.withPermit {
                                if (rateLimited.get()) {
                                    null
                                } else {
                                    withTimeoutOrNull(PER_CHECK_TIMEOUT_MS) {
                                        checkRepoHasInstallersCached(repo, searchPlatform)
                                    }
                                }
                            }
                        } catch (_: CancellationException) {
                            null
                        } catch (e: zed.rainxch.core.domain.model.error.RateLimitException) {
                            if (rateLimited.compareAndSet(false, true)) {
                                Logger.w { "GitHub: verify circuit breaker tripped (rate limit)" }
                            }
                            throw e
                        } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                            if (rateLimited.compareAndSet(false, true)) {
                                Logger.w { "GitHub: verify circuit breaker tripped (403/429)" }
                            }
                            throw e
                        }
                    }
                }
            }

        return buildList {
            for (i in items.indices) {
                currentCoroutineContext().ensureActive()
                val result =
                    try {
                        deferredChecks[i].await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: zed.rainxch.core.domain.model.error.RateLimitException) {
                        throw e
                    } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (result != null) add(result)
            }
        }
    }

    private suspend fun verifyGitlabBatch(
        items: List<GitLabProjectNetwork>,
        searchPlatform: DiscoveryPlatform,
    ): List<GithubRepoSummary> {
        val semaphore = Semaphore(VERIFY_CONCURRENCY)

        val deferredChecks =
            coroutineScope {
                items.map { project ->
                    async {
                        try {
                            semaphore.withPermit {
                                // gitlab.com latency from some networks runs
                                // past the GitHub check budget; a longer cap
                                // keeps slow-but-valid checks from being
                                // discarded, which starves each page.
                                withTimeoutOrNull(GITLAB_PER_CHECK_TIMEOUT_MS) {
                                    checkGitlabRepoHasInstallersCached(project, searchPlatform)
                                }
                            }
                        } catch (_: CancellationException) {
                            null
                        }
                    }
                }
            }

        return buildList {
            for (i in items.indices) {
                currentCoroutineContext().ensureActive()
                val result =
                    try {
                        deferredChecks[i].await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (result != null) add(result)
            }
        }
    }

    private suspend fun checkGitlabRepoHasInstallers(
        project: GitLabProjectNetwork,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        return try {
            val client = gitlabClientRegistry.clientFor(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST)
            val allReleases =
                client
                    .getReleases(project.pathWithNamespace, perPage = 5)
                    .getOrNull() ?: return null

            val stableRelease =
                allReleases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null || stableRelease.assets.isEmpty()) {
                return null
            }

            val hasRelevantAssets =
                stableRelease.assets.any { asset ->
                    assetMatchesPlatform(asset.name, targetPlatform)
                }

            if (hasRelevantAssets) {
                val assetNames = stableRelease.assets.map { it.name }
                val platforms = detectAvailablePlatforms(assetNames)
                val summary = project.toSummary(zed.rainxch.core.domain.utils.RepositoryUrlParser.GITLAB_HOST)
                summary.copy(
                    updatedAt = stableRelease.publishedAt ?: summary.updatedAt,
                    availablePlatforms = platforms,
                )
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun checkGitlabRepoHasInstallersCached(
        project: GitLabProjectNetwork,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        val key = "gitlab:${project.pathWithNamespace}:LATEST_PLATFORM_${targetPlatform.name}"
        val cached =
            cacheMutex.withLock {
                if (releaseCheckCache.contains(key)) releaseCheckCache.get(key) else null
            }
        if (cached != null ||
            cacheMutex.withLock {
                releaseCheckCache.contains(key) && releaseCheckCache.get(key) == null
            }
        ) {
            return cached
        }

        val result = checkGitlabRepoHasInstallers(project, targetPlatform)
        // Only positive checks are cached. A null can be a transient
        // release fetch failure, and caching it would hide the repo for
        // the rest of the process lifetime.
        if (result != null) {
            cacheMutex.withLock {
                releaseCheckCache.put(key, result)
            }
        }
        return result
    }

    private suspend fun verifyGitcodeBatch(
        items: List<GitCodeProjectNetwork>,
        searchPlatform: DiscoveryPlatform,
    ): List<GithubRepoSummary> {
        // Circuit breaker: the first 429 stops every check that has not
        // started yet. Burning more of the shared anonymous quota after
        // it is exhausted only delays recovery for everyone.
        val rateLimited =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val semaphore = Semaphore(VERIFY_CONCURRENCY)

        val deferredChecks =
            coroutineScope {
                items.map { project ->
                    async {
                        try {
                            semaphore.withPermit {
                                if (rateLimited.get()) {
                                    null
                                } else {
                                    withTimeoutOrNull(GITCODE_PER_CHECK_TIMEOUT_MS) {
                                        checkGitcodeRepoHasInstallersCached(project, searchPlatform)
                                    }
                                }
                            }
                        } catch (_: CancellationException) {
                            null
                        } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                            if (rateLimited.compareAndSet(false, true)) {
                                Logger.w {
                                    "GitCode: verify circuit breaker tripped (429), " +
                                        "skipping remaining candidates in this batch"
                                }
                            }
                            null
                        }
                    }
                }
            }

        return buildList {
            for (i in items.indices) {
                currentCoroutineContext().ensureActive()
                val result =
                    try {
                        deferredChecks[i].await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (result != null) add(result)
            }
        }
    }

    private suspend fun checkGitcodeRepoHasInstallers(
        project: GitCodeProjectNetwork,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        return try {
            val client =
                gitcodeClientRegistry.clientFor(
                    zed.rainxch.core.domain.utils.RepositoryUrlParser.GITCODE_HOST,
                )
            val owner = project.pathWithNamespace.substringBeforeLast('/')
            val repo = project.pathWithNamespace.substringAfterLast('/')
            val allReleases =
                client
                    .getReleases(owner, repo, perPage = 5)
                    .getOrElse { error ->
                        // 429 must reach the batch circuit breaker; other
                        // failures just drop this candidate.
                        if (error is zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                            throw error
                        }
                        return null
                    }

            val stableRelease =
                allReleases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null || stableRelease.assets.isEmpty()) {
                return null
            }

            val hasRelevantAssets =
                stableRelease.assets.any { asset ->
                    assetMatchesPlatform(asset.name, targetPlatform)
                }

            if (hasRelevantAssets) {
                val assetNames = stableRelease.assets.map { it.name }
                val platforms = detectAvailablePlatforms(assetNames)
                val summary =
                    project.toSummary(
                        zed.rainxch.core.domain.utils.RepositoryUrlParser.GITCODE_HOST,
                    )
                summary.copy(
                    updatedAt = stableRelease.publishedAt ?: summary.updatedAt,
                    availablePlatforms = platforms,
                )
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
            throw e
        } catch (e: Exception) {
            Logger.d {
                "GitCode: release verify failed for ${project.pathWithNamespace}: ${e.message}"
            }
            null
        }
    }

    private suspend fun checkGitcodeRepoHasInstallersCached(
        project: GitCodeProjectNetwork,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        val key = "gitcode:${project.pathWithNamespace}:LATEST_PLATFORM_${targetPlatform.name}"
        val cached =
            cacheMutex.withLock {
                if (releaseCheckCache.contains(key)) releaseCheckCache.get(key) else null
            }
        if (cached != null ||
            cacheMutex.withLock {
                releaseCheckCache.contains(key) && releaseCheckCache.get(key) == null
            }
        ) {
            return cached
        }

        val result = checkGitcodeRepoHasInstallers(project, targetPlatform)
        if (result != null) {
            cacheMutex.withLock {
                releaseCheckCache.put(key, result)
            }
        }
        return result
    }

    private suspend fun verifyGiteeBatch(
        items: List<GithubRepoSummary>,
        searchPlatform: DiscoveryPlatform,
    ): List<GithubRepoSummary> {
        val semaphore = Semaphore(VERIFY_CONCURRENCY)

        val deferredChecks =
            coroutineScope {
                items.map { summary ->
                    async {
                        try {
                            semaphore.withPermit {
                                withTimeoutOrNull(GITEE_PER_CHECK_TIMEOUT_MS) {
                                    checkGiteeRepoHasInstallersCached(summary, searchPlatform)
                                }
                            }
                        } catch (_: CancellationException) {
                            null
                        }
                    }
                }
            }

        return buildList {
            for (i in items.indices) {
                currentCoroutineContext().ensureActive()
                val result =
                    try {
                        deferredChecks[i].await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (result != null) add(result)
            }
        }
    }

    private suspend fun checkGiteeRepoHasInstallers(
        summary: GithubRepoSummary,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        return try {
            val client =
                giteeClientRegistry.clientFor(
                    zed.rainxch.core.domain.utils.RepositoryUrlParser.GITEE_HOST,
                )
            val allReleases =
                client
                    .getReleases(summary.owner.login, summary.name, perPage = 5)
                    .getOrNull() ?: return null

            val stableRelease =
                allReleases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null || stableRelease.assets.isEmpty()) {
                return null
            }

            val hasRelevantAssets =
                stableRelease.assets.any { asset ->
                    assetMatchesPlatform(asset.name, targetPlatform)
                }

            if (hasRelevantAssets) {
                val assetNames = stableRelease.assets.map { it.name }
                val platforms = detectAvailablePlatforms(assetNames)
                summary.copy(
                    updatedAt = stableRelease.publishedAt ?: summary.updatedAt,
                    availablePlatforms = platforms,
                )
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d {
                "Gitee: release verify failed for ${summary.fullName}: ${e.message}"
            }
            null
        }
    }

    private suspend fun checkGiteeRepoHasInstallersCached(
        summary: GithubRepoSummary,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        val key = "gitee:${summary.fullName}:LATEST_PLATFORM_${targetPlatform.name}"
        val cached =
            cacheMutex.withLock {
                if (releaseCheckCache.contains(key)) releaseCheckCache.get(key) else null
            }
        if (cached != null ||
            cacheMutex.withLock {
                releaseCheckCache.contains(key) && releaseCheckCache.get(key) == null
            }
        ) {
            return cached
        }

        val result = checkGiteeRepoHasInstallers(summary, targetPlatform)
        if (result != null) {
            cacheMutex.withLock {
                releaseCheckCache.put(key, result)
            }
        }
        return result
    }

    private fun buildSearchQuery(
        userQuery: String,
        language: ProgrammingLanguage,
    ): String {
        val clean = userQuery.trim()
        val q =
            if (clean.isBlank()) {
                "stars:>100"
            } else {
                "\"$clean\""
            }
        val scope = " in:name,description"
        val common = " archived:false fork:true"

        val languageFilter =
            if (language != ProgrammingLanguage.All && language.queryValue != null) {
                " language:${language.queryValue}"
            } else {
                ""
            }

        return ("$q$scope$common" + languageFilter).trim()
    }

    private fun assetMatchesPlatform(
        nameRaw: String,
        platform: DiscoveryPlatform,
    ): Boolean {
        val name = nameRaw.lowercase()
        return when (platform) {
            DiscoveryPlatform.All -> {
                name.endsWith(".apk") ||
                    name.endsWith(".msi") || name.endsWith(".exe") ||
                    name.endsWith(".dmg") || name.endsWith(".pkg") ||
                    name.endsWith(".appimage") || name.endsWith(".deb") ||
                    name.endsWith(".rpm") || name.endsWith(".pkg.tar.zst") ||
                    name.endsWith(".ipa")
            }

            DiscoveryPlatform.Android -> {
                name.endsWith(".apk")
            }

            DiscoveryPlatform.Windows -> {
                name.endsWith(".exe") || name.endsWith(".msi")
            }

            DiscoveryPlatform.Macos -> {
                name.endsWith(".dmg") || name.endsWith(".pkg")
            }

            DiscoveryPlatform.Linux -> {
                name.endsWith(".appimage") || name.endsWith(".deb") ||
                    name.endsWith(".rpm") || name.endsWith(".pkg.tar.zst")
            }

            DiscoveryPlatform.Ios -> {
                name.endsWith(".ipa")
            }
        }
    }

    private fun detectAvailablePlatforms(assetNames: List<String>): List<DiscoveryPlatform> =
        buildList {
            DiscoveryPlatform.entries
                .filter { it != DiscoveryPlatform.All }
                .forEach { platform ->
                    if (assetNames.any { assetMatchesPlatform(it, platform) }) {
                        add(platform)
                    }
                }
        }

    private suspend fun checkRepoHasInstallers(
        repo: GithubRepoNetworkModel,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        return try {
            val allReleases =
                httpClient
                    .executeRequest<List<GithubReleaseNetworkModel>> {
                        get("/repos/${repo.owner.login}/${repo.name}/releases") {
                            header("Accept", "application/vnd.github.v3+json")
                            parameter("per_page", 5)
                        }
                    }.getOrElse { error ->
                        if (error is zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
                            throw error
                        }
                        val status = error as? zed.rainxch.core.data.network.HttpStatusException
                        if (status != null && (status.status == 403 || status.status == 429)) {
                            zed.rainxch.core.data.network.ForgeRateLimitBreaker.trip(
                                "github.com",
                                status.retryAfterSeconds,
                                status.rateLimitResetEpochSeconds,
                            )
                            throw zed.rainxch.core.domain.model.error.ForgeRateLimitException(
                                host = "github.com",
                                tokenStored = isSignedIn(),
                                retryAfterSeconds =
                                    zed.rainxch.core.data.network.ForgeRateLimitBreaker
                                        .remainingSeconds("github.com"),
                            )
                        }
                        return null
                    }

            val stableRelease =
                allReleases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null || stableRelease.assets.isEmpty()) {
                return null
            }

            val hasRelevantAssets =
                stableRelease.assets.any { asset ->
                    assetMatchesPlatform(asset.name, targetPlatform)
                }

            if (hasRelevantAssets) {
                val assetNames = stableRelease.assets.map { it.name }
                val platforms = detectAvailablePlatforms(assetNames)
                val summary = repo.toSummary()
                summary.copy(
                    updatedAt = stableRelease.publishedAt ?: summary.updatedAt,
                    availablePlatforms = platforms,
                )
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: zed.rainxch.core.domain.model.error.RateLimitException) {
            throw e
        } catch (e: zed.rainxch.core.domain.model.error.ForgeRateLimitException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun checkRepoHasInstallersCached(
        repo: GithubRepoNetworkModel,
        targetPlatform: DiscoveryPlatform,
    ): GithubRepoSummary? {
        val key = "${repo.owner.login}/${repo.name}:LATEST_PLATFORM_${targetPlatform.name}"
        val cached =
            cacheMutex.withLock {
                if (releaseCheckCache.contains(key)) releaseCheckCache.get(key) else null
            }
        if (cached != null ||
            cacheMutex.withLock {
                releaseCheckCache.contains(key) && releaseCheckCache.get(key) == null
            }
        ) {
            return cached
        }

        val result = checkRepoHasInstallers(repo, targetPlatform)
        if (result != null) {
            cacheMutex.withLock {
                releaseCheckCache.put(key, result)
            }
        }
        return result
    }

    // Explore invariant: one fetch-more tap must not declare EXHAUSTED on
    // the first page that filters to zero (a page of mirrors or no-APK
    // repos) while later pages still hold native repos. Keep paging until
    // results appear, a short raw page marks the true end (hasMore false
    // with a successful fetch), or MAX_EXPLORE_EMPTY_PAGES consecutive
    // empty or failed pages bound the tap. The returned page is the last
    // page fetched so the caller continues from there.
    private suspend fun exploreSkippingEmptyPages(
        tag: String,
        query: String,
        startPage: Int,
        fetch: suspend (Int) -> PaginatedDiscoveryRepositories?,
    ): ExploreResult {
        var page = startPage
        var emptyPages = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val result = fetch(page)
            val repos = result?.repos.orEmpty()
            Logger.d {
                "$tag: explore '$query' page $page repos=${repos.size} " +
                    "hasMore=${result?.hasMore} failed=${result == null}"
            }
            if (repos.isNotEmpty()) {
                return ExploreResult(repos = repos, page = page, hasMore = result?.hasMore == true)
            }
            if (result != null && !result.hasMore) {
                return ExploreResult(repos = emptyList(), page = page, hasMore = false)
            }
            emptyPages++
            if (emptyPages >= MAX_EXPLORE_EMPTY_PAGES) {
                Logger.w {
                    "$tag: explore '$query' stopping after $emptyPages empty pages at page $page"
                }
                // Not proven exhausted, but this tap is bounded. hasMore
                // stays true so the next tap resumes from the next page.
                return ExploreResult(repos = emptyList(), page = page, hasMore = true)
            }
            page++
        }
    }

    override suspend fun exploreFromGitlab(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): ExploreResult =
        exploreSkippingEmptyPages("GitLab", query, page) {
            fallbackGitlabSearch(query, platform, it)
        }

    override suspend fun exploreFromGitcode(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): ExploreResult =
        exploreSkippingEmptyPages("GitCode", query, page) {
            fallbackGitcodeSearch(query, platform, it)
        }

    override suspend fun exploreFromGitee(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): ExploreResult =
        exploreSkippingEmptyPages("Gitee", query, page) {
            fallbackGiteeSearch(query, platform, it)
        }

    override suspend fun exploreFromGithub(
        query: String,
        platform: DiscoveryPlatform,
        page: Int,
    ): ExploreResult {
        val platformSlug =
            when (platform) {
                DiscoveryPlatform.Android -> "android"
                DiscoveryPlatform.Windows -> "windows"
                DiscoveryPlatform.Macos -> "macos"
                DiscoveryPlatform.Linux -> "linux"
                DiscoveryPlatform.Ios -> "ios"
                DiscoveryPlatform.All -> null
            }

        val response =
            backendApiClient
                .searchExplore(
                    query = query,
                    platform = platformSlug,
                    page = page,
                ).getOrThrow()

        return ExploreResult(
            repos = response.items.map { it.toSummary() },
            page = response.page,
            hasMore = response.hasMore,
        )
    }
}
