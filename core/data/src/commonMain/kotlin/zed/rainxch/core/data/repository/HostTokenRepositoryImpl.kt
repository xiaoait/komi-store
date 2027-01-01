package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.network.ForgeRateLimitBreaker
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.error.TokenValidationException
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

class HostTokenRepositoryImpl(
    private val ksafe: KSafe,
    private val httpClient: HttpClient,
    private val cacheManager: CacheManager,
) : HostTokenRepository {
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rmwLock = Mutex()
    private val cache = MutableStateFlow<List<HostToken>>(emptyList())
    private val loadOnce = Mutex()

    @Volatile private var loaded = false

    private val json = Json { ignoreUnknownKeys = true }

    init {

        initScope.launch { runCatching { ensureLoaded() } }
    }

    override fun observeAll(): Flow<List<HostToken>> = cache.asStateFlow().onStart { ensureLoaded() }

    override suspend fun get(host: String): HostToken? {
        ensureLoaded()
        val key = HostNames.normalize(host)
        return cache.value.firstOrNull { it.host == key }
    }

    override suspend fun set(
        host: String,
        token: String,
        displayName: String?,
    ) {
        val key = HostNames.normalize(host)
        if (key.isBlank() || token.isBlank()) return
        rmwLock.withLock {
            ensureLoadedLocked()
            val now = Clock.System.now().toEpochMilliseconds()
            val updated =
                HostToken(
                    host = key,
                    token = token,
                    displayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
                    createdAtEpochMillis = now,
                )
            val next = cache.value.filterNot { it.host == key } + updated
            persistOrThrow(next)
        }
        invalidatePlatformCaches(key)
    }

    override suspend fun delete(host: String) {
        val key = HostNames.normalize(host)
        rmwLock.withLock {
            ensureLoadedLocked()
            val before = cache.value
            val after = before.filterNot { it.host == key }
            if (after.size == before.size) return@withLock
            persistOrThrow(after)
        }
        invalidatePlatformCaches(key)
    }

    // Detail and release entries fetched anonymously can be empty or
    // partial (Gitee hides releases, AtomGit shares a robot quota), and
    // search results were verified under the old quota. A token change
    // must refetch them instead of serving the empty answer for hours.
    private suspend fun invalidatePlatformCaches(host: String) {
        ForgeRateLimitBreaker.clear(host)
        val tag =
            when (host) {
                HostNames.GITLAB -> "gitlab"
                HostNames.GITCODE -> "gitcode"
                HostNames.GITEE -> "gitee"
                else -> null
            }
        val prefixes =
            if (tag != null) {
                listOf(
                    "details:releases:$tag:",
                    "details:repo:$tag:",
                    "details:stats:$tag:",
                    "details:readme:$tag:",
                )
            } else {
                listOf(
                    "details:releases:forgejo:v2:$host:",
                    "details:repo:forgejo:$host:",
                    "details:stats:forgejo:v2:$host:",
                    "details:readme:forgejo:v2:$host:",
                )
            }
        prefixes.forEach { cacheManager.invalidateByPrefix(it) }
        // Search keys end with the source tag, so prefix invalidation
        // cannot scope them; token changes are rare, clear search whole.
        cacheManager.invalidateByPrefix("search:v2:")
        Logger.d { "HostToken: invalidated detail/release/search caches for $host after token change" }
    }

    override suspend fun validate(
        host: String,
        token: String,
    ): Result<TokenValidation> {
        val key = HostNames.normalize(host)
        if (key.isBlank()) return Result.failure(IllegalArgumentException("blank host"))
        return try {
            // GitCode classic tokens can validate on one transport and be
            // rejected on releases with another, so validation walks the
            // same transports the client retries: Bearer, PRIVATE-TOKEN,
            // access_token query, then Bearer on the alternate API host.
            val attempts: List<Pair<String, Map<String, String>>> =
                if (key == HostNames.GITCODE) {
                    listOf(
                        "https://api.gitcode.com/api/v5/user" to
                            mapOf(HttpHeaders.Authorization to "Bearer $token"),
                        "https://api.gitcode.com/api/v5/user" to
                            mapOf("PRIVATE-TOKEN" to token),
                        "https://api.gitcode.com/api/v5/user?access_token=${token.encodeURLParameter()}" to
                            emptyMap(),
                        "https://api.atomgit.com/api/v5/user" to
                            mapOf(HttpHeaders.Authorization to "Bearer $token"),
                    )
                } else {
                    listOf(buildUserUrl(key, token) to emptyMap())
                }
            var validation: TokenValidation? = null
            var lastError: Throwable? = null
            for ((url, extraHeaders) in attempts) {
                try {
                    val response =
                        httpClient.get(url) {
                            accept(ContentType.Application.Json)
                            // GitLab and GitCode take Bearer, not the GitHub
                            // `token` scheme. Gitee takes no header at all;
                            // its token rides in the access_token query
                            // parameter of the url.
                            if (key != HostNames.GITEE && key != HostNames.GITCODE) {
                                val scheme = if (key == HostNames.GITLAB) "Bearer" else "token"
                                header(HttpHeaders.Authorization, "$scheme $token")
                            }
                            extraHeaders.forEach { (name, value) -> header(name, value) }
                            header(HttpHeaders.UserAgent, "GithubStore/1.0 (host-token-validate)")
                        }
                    validation = mapValidation(response)
                    if (key == HostNames.GITCODE) {
                        Logger.d { "GitCode: token validation ok via $url" }
                    }
                    break
                } catch (e: TokenValidationException.HttpStatus) {
                    lastError = e
                    if (e.status != 401 && e.status != 403) throw e
                    Logger.w { "GitCode: token validation rejected via $url (HTTP ${e.status})" }
                }
            }
            val validationResult = validation ?: throw (lastError ?: IllegalStateException("validation failed"))
            if (key == HostNames.GITCODE) {
                Logger.d { "GitCode: token validation ok for ${validationResult.login}" }
            }
            if (key == HostNames.GITEE) {
                Logger.d { "Gitee: token validation ok for ${validationResult.login}" }
            }
            Result.success(validationResult)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            Result.failure(TokenValidationException.Unreachable(e))
        } catch (e: UnresolvedAddressException) {
            Result.failure(TokenValidationException.Unreachable(e))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun buildUserUrl(
        host: String,
        token: String,
    ): String =
        when (host) {
            HostNames.GITHUB -> {
                "https://api.github.com/user"
            }

            HostNames.GITLAB -> {
                "https://gitlab.com/api/v4/user"
            }

            HostNames.GITCODE -> {
                "https://api.gitcode.com/api/v5/user"
            }

            HostNames.GITEE -> {
                "https://gitee.com/api/v5/user?access_token=${token.encodeURLParameter()}"
            }

            else -> {
                "https://$host/api/v1/user"
            }
        }

    private suspend fun mapValidation(response: HttpResponse): TokenValidation {
        val status = response.status
        if (status.value !in 200..299) throw TokenValidationException.HttpStatus(status.value)
        val login =
            runCatching {
                val text = response.bodyAsText()
                // GitLab's /user answers `username`, GitHub and Forgejo answer `login`.
                val pattern = Regex("\"(?:login|username)\"\\s*:\\s*\"([^\"]+)\"")
                pattern.find(text)?.groupValues?.getOrNull(1)
            }.getOrNull()
        val scopesHeader = response.headers["X-OAuth-Scopes"].orEmpty()
        val scopes =
            if (scopesHeader.isBlank()) {
                emptyList()
            } else {
                scopesHeader.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
        val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
        return TokenValidation(login = login, scopes = scopes, rateLimitRemaining = remaining)
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadOnce.withLock {
            if (loaded) return
            ensureLoadedLocked()
        }
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val raw = runCatching { ksafe.get(KEY_TOKENS_JSON, "") }.getOrDefault("")
        val list =
            if (raw.isBlank()) {
                emptyList()
            } else {
                runCatching { json.decodeFromString(ListSerializer(HostToken.serializer()), raw) }
                    .getOrDefault(emptyList())
            }
        cache.value = list
        loaded = true
    }

    private suspend fun persistOrThrow(list: List<HostToken>) {
        val previous = cache.value
        val encoded = json.encodeToString(ListSerializer(HostToken.serializer()), list)
        try {
            ksafe.put(KEY_TOKENS_JSON, encoded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            cache.value = previous
            throw t
        }
        cache.value = list
    }

    private companion object {
        const val KEY_TOKENS_JSON = "host_tokens_v1"
    }
}
