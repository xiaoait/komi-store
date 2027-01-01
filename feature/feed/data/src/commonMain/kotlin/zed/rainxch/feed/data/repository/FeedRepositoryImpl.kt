package zed.rainxch.feed.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.dto.BackendFeedResponse
import zed.rainxch.core.data.dto.GitLabProjectNetwork
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GitLabClientRegistry
import zed.rainxch.core.data.network.OFFLINE_MIRROR_BASE
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.utils.RepositoryUrlParser
import zed.rainxch.core.domain.utils.assetPlatformOf
import zed.rainxch.feed.domain.model.FeedPage
import zed.rainxch.feed.domain.repository.FeedRepository
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class FeedRepositoryImpl(
    private val backendApiClient: BackendApiClient,
    private val gitlabClientRegistry: GitLabClientRegistry,
    private val cacheManager: CacheManager,
    private val logger: KomiStoreLogger,
) : FeedRepository {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val offlineClient =
        HttpClient {
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 10_000
            }
            expectSuccess = false
        }

    private val mixinCacheMutex = Mutex()
    private val mixinCache = mutableMapOf<DiscoveryPlatform, Pair<Instant, List<GithubRepoSummary>>>()

    override suspend fun getFeed(
        platform: DiscoveryPlatform,
        page: Int,
        forceRefresh: Boolean,
    ): Result<FeedPage> =
        withContext(Dispatchers.IO) {
            val slug = platform.toApiSlug()
            val token = slug ?: ALL_TOKEN
            val today = todayUtc()
            val readKey = cacheKey(token, page, today)

            if (!forceRefresh) {
                runCatching { cacheManager.get<BackendFeedResponse>(readKey) }
                    .getOrNull()
                    ?.let { return@withContext Result.success(it.toFeedPage(fromCache = true, platform = platform)) }
            }

            backendApiClient.getFeed(slug, page).fold(
                onSuccess = { response ->
                    val writeKey = cacheKey(token, page, response.rotation.ifBlank { today })
                    runCatching { cacheManager.put(writeKey, response, CacheManager.FEED) }
                    Result.success(response.toFeedPage(fromCache = false, platform = platform))
                },
                onFailure = { error ->
                    runCatching { cacheManager.getStale<BackendFeedResponse>(readKey) }
                        .getOrNull()
                        ?.let { return@withContext Result.success(it.toFeedPage(fromCache = true, platform = platform)) }

                    if (page == 1) {
                        fetchOffline(platform)?.let { return@withContext Result.success(it) }
                    }
                    Result.failure(error)
                },
            )
        }

    override suspend fun getGitlabMixins(
        platform: DiscoveryPlatform,
        forceRefresh: Boolean,
    ): List<GithubRepoSummary> {
        val topic =
            when (platform) {
                DiscoveryPlatform.Android, DiscoveryPlatform.All -> "android"
                DiscoveryPlatform.Windows -> "windows"
                DiscoveryPlatform.Macos -> "macos"
                DiscoveryPlatform.Linux -> "linux"
                DiscoveryPlatform.Ios -> return emptyList()
            }

        if (!forceRefresh) {
            val cached = mixinCacheMutex.withLock { mixinCache[platform] }
            if (cached != null && Clock.System.now() - cached.first < MIXIN_CACHE_TTL) {
                return cached.second
            }
        }

        val mixins =
            try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    val client = gitlabClientRegistry.clientFor(RepositoryUrlParser.GITLAB_HOST)
                    val candidates =
                        client
                            .listProjectsByTopic(topic = topic, perPage = MIXIN_CANDIDATES)
                            .getOrNull()
                            .orEmpty()
                    if (candidates.isEmpty()) {
                        emptyList()
                    } else {
                        val semaphore = Semaphore(MIXIN_VERIFY_CONCURRENCY)
                        coroutineScope {
                            candidates
                                .map { project ->
                                    async {
                                        semaphore.withPermit {
                                            withTimeoutOrNull(MIXIN_CHECK_TIMEOUT_MS) {
                                                verifyGitlabMixin(project, platform)
                                            }
                                        }
                                    }
                                }.awaitAll()
                                .filterNotNull()
                                .take(MIXIN_LIMIT)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("GitLab mix-ins failed: ${e.message}")
                emptyList()
            }

        mixinCacheMutex.withLock {
            mixinCache[platform] = Clock.System.now() to mixins
        }
        return mixins
    }

    private suspend fun verifyGitlabMixin(
        project: GitLabProjectNetwork,
        platform: DiscoveryPlatform,
    ): GithubRepoSummary? =
        try {
            val client = gitlabClientRegistry.clientFor(RepositoryUrlParser.GITLAB_HOST)
            val releases =
                client
                    .getReleases(project.pathWithNamespace, perPage = 5)
                    .getOrNull()
                    .orEmpty()
            val stable =
                releases.firstOrNull { it.draft != true && it.prerelease != true }
            if (stable == null || stable.assets.isEmpty()) {
                null
            } else {
                val assetPlatforms =
                    stable.assets
                        .mapNotNull { assetPlatformOf(it.name) }
                        .distinct()
                val matches =
                    if (platform == DiscoveryPlatform.All) {
                        assetPlatforms.isNotEmpty()
                    } else {
                        platform in assetPlatforms
                    }
                if (!matches) {
                    null
                } else {
                    val summary = project.toSummary(RepositoryUrlParser.GITLAB_HOST)
                    summary.copy(
                        updatedAt = stable.publishedAt ?: summary.updatedAt,
                        availablePlatforms = assetPlatforms,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun fetchOffline(platform: DiscoveryPlatform): FeedPage? {
        val slugs =
            when (platform) {
                DiscoveryPlatform.All -> listOf("android", "windows", "macos", "linux")
                else -> listOfNotNull(platform.toApiSlug())
            }
        if (slugs.isEmpty()) return null

        val responses =
            coroutineScope {
                slugs.map { slug -> async { fetchOfflineFile(slug) } }.awaitAll().filterNotNull()
            }
        if (responses.isEmpty()) return null

        val merged = responses.flatMap { it.items }.distinctBy { it.id }
        return FeedPage(
            items = merged.map { it.toSummary(platform) },
            page = 1,
            hasMore = false,
            rotation = responses.firstOrNull()?.rotation.orEmpty(),
            fromCache = true,
            isOffline = true,
        )
    }

    private suspend fun fetchOfflineFile(slug: String): BackendFeedResponse? =
        try {
            val url = "$OFFLINE_MIRROR_BASE/cached-data/feed/$slug.json"
            val response = offlineClient.get(url)
            if (response.status.isSuccess()) {
                json.decodeFromString<BackendFeedResponse>(response.bodyAsText())
            } else {
                logger.error("Feed offline fetch HTTP ${response.status.value} from $url")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Feed offline fetch failed for $slug: ${e.message}")
            null
        }

    private fun BackendFeedResponse.toFeedPage(
        fromCache: Boolean,
        platform: DiscoveryPlatform,
    ): FeedPage =
        FeedPage(
            items = items.map { it.toSummary(platform) },
            page = page,
            hasMore = hasMore,
            rotation = rotation,
            fromCache = fromCache,
        )

    private fun cacheKey(
        token: String,
        page: Int,
        rotation: String,
    ): String = "feed:$token:$page:$rotation"

    private fun todayUtc(): String =
        Clock.System
            .now()
            .toLocalDateTime(TimeZone.UTC)
            .date
            .toString()

    private fun DiscoveryPlatform.toApiSlug(): String? =
        when (this) {
            DiscoveryPlatform.Android -> "android"
            DiscoveryPlatform.Windows -> "windows"
            DiscoveryPlatform.Macos -> "macos"
            DiscoveryPlatform.Linux -> "linux"
            DiscoveryPlatform.Ios -> "ios"
            DiscoveryPlatform.All -> null
        }

    companion object {
        private const val ALL_TOKEN = "all"
        private const val MIXIN_CANDIDATES = 15
        private const val MIXIN_LIMIT = 8
        private const val MIXIN_VERIFY_CONCURRENCY = 8
        private const val MIXIN_CHECK_TIMEOUT_MS = 5_000L
        private val MIXIN_CACHE_TTL = 1.hours
    }
}
