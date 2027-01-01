package zed.rainxch.core.data.network

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.dto.GiteeAttachFileNetwork
import zed.rainxch.core.data.dto.GiteeReadmeNetwork
import zed.rainxch.core.data.dto.GiteeReleaseNetwork
import zed.rainxch.core.data.dto.GiteeRepoNetwork
import zed.rainxch.core.data.dto.GiteeSearchHitNetwork
import zed.rainxch.core.data.dto.GiteeSearchResponse
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toReleaseAssetNetwork
import zed.rainxch.core.data.mappers.toReleaseNetwork
import zed.rainxch.core.domain.model.error.ForgeAuthException
import zed.rainxch.core.domain.model.error.ForgeNotFoundException
import zed.rainxch.core.domain.model.error.ForgeRateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class GiteeApiClient(
    private val host: String,
    proxyConfig: ProxyConfig = ProxyConfig.System,
    private val hostTokenRepository: HostTokenRepository,
) {
    // The v5 API lives on the web host itself, not an api subdomain.
    private val baseUrl: String = "https://$host/api/v5"

    private val client: HttpClient =
        createPlatformHttpClient(proxyConfig).config {
            install(ContentNegotiation) {
                json(JSON)
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 60_000
                connectTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
            }
            install(HttpRequestRetry) {
                maxRetries = 3
                retryIf { _, response -> response.status.value in 500..<600 }
                retryOnExceptionIf { _, cause ->
                    cause is HttpRequestTimeoutException ||
                        cause is UnresolvedAddressException ||
                        cause is IOException
                }
                exponentialDelay()
            }
            install(HttpRedirect) { checkHttpMethod = false }
            expectSuccess = false
            defaultRequest {
                url(baseUrl)
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
            }
        }

    // Gitee takes the token as an access_token query parameter, not an
    // Authorization header, so it is read per request and attached here;
    // reading it per request keeps token edits effective without a restart.
    private suspend fun accessToken(): String? =
        try {
            hostTokenRepository
                .get(host)
                ?.token
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    // Releases are hidden anonymously and only appear with a token, so
    // callers check this before spending verification calls on a repo
    // whose releases cannot be seen yet.
    suspend fun hasToken(): Boolean = accessToken() != null

    // A rejected token answers 401 even on endpoints that work
    // anonymously. The documented transport is the access_token query
    // parameter; if that is rejected, retry once with a Bearer header
    // before falling back to anonymous, mirroring the GitCode transport
    // walk. The working transport is remembered for later requests.
    @Volatile
    private var preferBearerHeader: Boolean = false

    private fun Result<*>.isAuthRejection(): Boolean {
        val message = exceptionOrNull()?.message.orEmpty()
        return message.contains("HTTP 401") || message.contains("HTTP 403")
    }

    private suspend fun <T> executeWithTokenFallback(
        step: String,
        block: suspend (String?, Boolean) -> Result<T>,
    ): Result<T> {
        val token = accessToken()
        // The breaker guards the shared anonymous quota only. A stored
        // token carries its own quota and must never be blocked by a
        // cooldown earned anonymously.
        if (token == null) {
            ForgeRateLimitBreaker.remainingSeconds(host)?.let { remaining ->
                Logger.d { "Gitee: $step skipped, rate-limit cooldown ${remaining}s left" }
                return Result.failure(ForgeRateLimitException(host, false, remaining))
            }
            return block(null, false).mapRateLimit(step, tokenStored = false)
        }
        val transports = if (preferBearerHeader) listOf(true, false) else listOf(false, true)
        for (useHeader in transports) {
            val result = block(token, useHeader)
            if (result.isSuccess) {
                if (preferBearerHeader != useHeader) {
                    preferBearerHeader = useHeader
                    Logger.d { "Gitee: $step succeeded via bearerHeader=$useHeader" }
                }
                return result.mapRateLimit(step, tokenStored = true)
            }
            if (!result.isAuthRejection()) {
                return result.mapRateLimit(step, tokenStored = true)
            }
            Logger.w { "Gitee: $step auth rejected via bearerHeader=$useHeader, trying next transport" }
        }
        val anonymous = block(null, false)
        // A stored token rejected on every transport is the reason to
        // show; an anonymous fallback 429 must not mask it with an
        // add token hint and anonymous cooldown. Anonymous success
        // still returns data.
        return if (anonymous.isSuccess) {
            anonymous
        } else {
            Logger.w {
                "Gitee: $step token rejected on every transport, host=$host " +
                    "tokenPresent=true status=${anonymous.exceptionOrNull()?.message} " +
                    "breaker=${ForgeRateLimitBreaker.remainingSeconds(host)}"
            }
            Result.failure(ForgeAuthException(host))
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyAuth(
        token: String?,
        useBearerHeader: Boolean,
    ) {
        if (token == null) return
        if (useBearerHeader) {
            header(HttpHeaders.Authorization, "Bearer $token")
        } else {
            parameter("access_token", token)
        }
    }

    // A 429 is a failed read, never an empty release list. Surface it
    // typed so detail and update check can say so instead of reporting
    // no versions or no update.
    private fun <T> Result<T>.mapRateLimit(
        step: String,
        tokenStored: Boolean,
    ): Result<T> {
        val error = exceptionOrNull() ?: return this
        val message = error.message.orEmpty()
        if (message.contains("HTTP 404")) {
            Logger.w { "Gitee: $step not found (404), host=$host, tokenPresent=$tokenStored" }
            return Result.failure(ForgeNotFoundException(host))
        }
        if (tokenStored && (message.contains("HTTP 401") || message.contains("HTTP 403"))) {
            Logger.w { "Gitee: $step token rejected, host=$host, tokenPresent=true" }
            return Result.failure(ForgeAuthException(host))
        }
        if (!message.contains("HTTP 429")) return this
        val status = error as? HttpStatusException
        // Only anonymous 429s trip the breaker; a tokened 429 is the
        // user's own quota and must not block later anonymous calls.
        if (!tokenStored) {
            ForgeRateLimitBreaker.trip(host, status?.retryAfterSeconds, status?.rateLimitResetEpochSeconds)
        }
        Logger.w {
            "Gitee: $step rate limited (429), tokenStored=$tokenStored, " +
                "remaining=${status?.rateLimitRemaining}, retryAfter=${status?.retryAfterSeconds}"
        }
        return Result.failure(
            ForgeRateLimitException(host, tokenStored, status?.retryAfterSeconds ?: ForgeRateLimitBreaker.remainingSeconds(host)),
        )
    }

    // Search runs on the public so.gitee.com index, which is anonymous;
    // the stored token is never sent to that host.
    suspend fun searchRepositories(
        query: String,
        page: Int = 1,
        perPage: Int = 30,
    ): Result<List<GiteeSearchHitNetwork>> {
        val result =
            client
                .executeRequest<GiteeSearchResponse> {
                    get(SEARCH_INDEX_URL) {
                        parameter("query", SEARCH_WIDGET_QUERY)
                        parameter("q", query)
                        parameter("from", (page - 1).coerceAtLeast(0) * perPage)
                        parameter("size", perPage)
                    }
                }.map { it.hits.hits }
        result.onFailure { error ->
            Logger.w { "Gitee: search failed for \"$query\": ${error.message}" }
        }
        return result
    }

    suspend fun getProject(
        owner: String,
        repo: String,
    ): Result<GiteeRepoNetwork> {
        val result =
            executeWithTokenFallback("project $owner/$repo") { token, useHeader ->
                client.executeRequest<GiteeRepoNetwork> {
                    get("$baseUrl/repos/$owner/$repo") {
                        applyAuth(token, useHeader)
                    }
                }
            }
        result.onFailure { error ->
            Logger.w { "Gitee: project lookup failed for $owner/$repo: ${error.message}" }
        }
        return result
    }

    // Anonymous releases come back as an empty list rather than an error,
    // so an empty result without a token means hidden, not absent. When a
    // release embeds no assets, its attach files are fetched from the
    // per release endpoint and folded in before mapping.
    suspend fun getReleases(
        owner: String,
        repo: String,
        perPage: Int = 50,
    ): Result<List<ReleaseNetwork>> {
        val result =
            executeWithTokenFallback("releases $owner/$repo") { token, useHeader ->
                val releases =
                    client.executeRequest<List<GiteeReleaseNetwork>> {
                        get("$baseUrl/repos/$owner/$repo/releases") {
                            applyAuth(token, useHeader)
                        }
                    }
                releases.fold(
                    onSuccess = { list ->
                        val projectWebUrl = "https://$host/$owner/$repo"
                        val filled =
                            list.take(perPage).map { release ->
                                fillAttachFiles(owner, repo, release, token)
                            }
                        Result.success(filled.map { it.toReleaseNetwork(projectWebUrl) })
                    },
                    onFailure = { error -> Result.failure(error) },
                )
            }
        result.onFailure { error ->
            Logger.w { "Gitee: releases failed for $owner/$repo: ${error.message}" }
        }
        return result
    }

    private suspend fun fillAttachFiles(
        owner: String,
        repo: String,
        release: GiteeReleaseNetwork,
        token: String?,
    ): GiteeReleaseNetwork {
        val releaseId = release.id ?: return release
        if (release.assets.isNotEmpty()) return release
        val attachFiles =
            client.executeRequest<List<GiteeAttachFileNetwork>> {
                get("$baseUrl/repos/$owner/$repo/releases/$releaseId/attach_files") {
                    if (token != null) parameter("access_token", token)
                }
            }
        return attachFiles.fold(
            onSuccess = { files ->
                release.copy(assets = files.map { it.toReleaseAssetNetwork() })
            },
            onFailure = { error ->
                Logger.w {
                    "Gitee: attach files failed for $owner/$repo release $releaseId: " +
                        "${error.message}"
                }
                release
            },
        )
    }

    // A missing readme is a normal state, not an error, so 404 and an
    // undecodable payload both answer null; other failures stay failures.
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun getReadme(
        owner: String,
        repo: String,
    ): Result<String?> {
        val result =
            executeWithTokenFallback("readme $owner/$repo") { token, useHeader ->
                client.executeRequest<GiteeReadmeNetwork> {
                    get("$baseUrl/repos/$owner/$repo/readme") {
                        applyAuth(token, useHeader)
                    }
                }
            }
        return result.fold(
            onSuccess = { readme ->
                val content = readme.content ?: return@fold Result.success(null)
                if (readme.encoding != null && readme.encoding != "base64") {
                    return@fold Result.success(content)
                }
                try {
                    Result.success(Base64.Mime.decode(content).decodeToString())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w { "Gitee: readme decode failed for $owner/$repo: ${e.message}" }
                    Result.success(null)
                }
            },
            onFailure = { error ->
                if (error.message.orEmpty().contains("HTTP 404")) {
                    Result.success(null)
                } else {
                    Logger.w { "Gitee: readme failed for $owner/$repo: ${error.message}" }
                    Result.failure(error)
                }
            },
        )
    }

    fun close() {
        runCatching { client.close() }
    }

    companion object {
        // Public search widget endpoint behind the site search page; the
        // widget id and query value are part of its anonymous address.
        private const val SEARCH_INDEX_URL =
            "https://so.gitee.com/v1/search/widget/wong1slagnlmzwvsu5ya"
        private const val SEARCH_WIDGET_QUERY = "1048"

        private val JSON =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
            }
    }
}
