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
import zed.rainxch.core.data.dto.ForgejoRepoNetworkModel
import zed.rainxch.core.data.dto.ForgejoSearchResponse
import zed.rainxch.core.data.dto.GithubReadmeResponseDto
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.network.interceptor.HostTokenInterceptor
import zed.rainxch.core.domain.model.error.ForgeAuthException
import zed.rainxch.core.domain.model.error.ForgeNotFoundException
import zed.rainxch.core.domain.model.error.ForgeRateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException

class ForgejoApiClient(
    private val host: String,
    proxyConfig: ProxyConfig = ProxyConfig.System,
    private val hostTokenRepository: HostTokenRepository,
) {
    private val baseUrl: String = "https://$host/api/v1"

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
            install(HostTokenInterceptor) { repository = hostTokenRepository }
            expectSuccess = false
            defaultRequest {
                url(baseUrl)
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, "GithubStore/1.0 (KMP)")
            }
        }

    suspend fun getRepository(
        owner: String,
        repo: String,
    ): Result<ForgejoRepoNetworkModel> =
        guarded("repository $owner/$repo") {
            client.executeRequest {
                get("$baseUrl/repos/$owner/$repo")
            }
        }

    suspend fun getReleases(
        owner: String,
        repo: String,
        perPage: Int = 50,
        page: Int = 1,
    ): Result<List<ReleaseNetwork>> =
        guarded("releases $owner/$repo") {
            client.executeRequest {
                get("$baseUrl/repos/$owner/$repo/releases") {
                    parameter("limit", perPage)
                    parameter("page", page)
                }
            }
        }

    suspend fun getLatestRelease(
        owner: String,
        repo: String,
    ): Result<ReleaseNetwork> =
        guarded("latest release $owner/$repo") {
            client.executeRequest {
                get("$baseUrl/repos/$owner/$repo/releases/latest")
            }
        }

    suspend fun searchRepositories(
        query: String,
        page: Int = 1,
        limit: Int = 30,
    ): Result<ForgejoSearchResponse> =
        guarded("search") {
            client.executeRequest {
                get("$baseUrl/repos/search") {
                    parameter("q", query)
                    parameter("page", page)
                    parameter("limit", limit)
                }
            }
        }

    suspend fun getContentsFile(
        owner: String,
        repo: String,
        filepath: String,
        ref: String,
    ): Result<GithubReadmeResponseDto> =
        guarded("contents $owner/$repo") {
            client.executeRequest {
                get("$baseUrl/repos/$owner/$repo/contents/$filepath") {
                    parameter("ref", ref)
                }
            }
        }

    suspend fun listContentsRoot(
        owner: String,
        repo: String,
        ref: String,
    ): Result<List<GithubReadmeResponseDto>> =
        guarded("contents $owner/$repo") {
            client.executeRequest {
                get("$baseUrl/repos/$owner/$repo/contents") {
                    parameter("ref", ref)
                }
            }
        }

    private suspend fun tokenStored(): Boolean =
        try {
            hostTokenRepository.get(host)?.token?.isNotBlank() == true
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    // Codeberg throttles site-wide search with 429 while releases keep
    // working. A 429 is a failed read, never an empty result, and the
    // breaker stops repeat calls to this host during the cooldown.
    private suspend fun <T> guarded(
        step: String,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val tokenStored = tokenStored()
        if (!tokenStored) {
            ForgeRateLimitBreaker.remainingSeconds(host)?.let { remaining ->
                Logger.d { "Forgejo: $step on $host skipped, rate-limit cooldown ${remaining}s left" }
                return Result.failure(ForgeRateLimitException(host, tokenStored, remaining))
            }
        }
        val result = block()
        val error = result.exceptionOrNull() ?: return result
        val message = error.message.orEmpty()
        if (message.contains("HTTP 404")) {
            Logger.w { "Forgejo: $step not found (404), host=$host, tokenPresent=$tokenStored" }
            return Result.failure(ForgeNotFoundException(host))
        }
        if (tokenStored && (message.contains("HTTP 401") || message.contains("HTTP 403"))) {
            Logger.w { "Forgejo: $step token rejected, host=$host, tokenPresent=true" }
            return Result.failure(ForgeAuthException(host))
        }
        if (!message.contains("HTTP 429")) return result
        val status = error as? HttpStatusException
        if (!tokenStored) {
            ForgeRateLimitBreaker.trip(host, status?.retryAfterSeconds, status?.rateLimitResetEpochSeconds)
        }
        Logger.w {
            "Forgejo: $step on $host rate limited (429), tokenStored=$tokenStored, " +
                "remaining=${status?.rateLimitRemaining}, retryAfter=${status?.retryAfterSeconds}"
        }
        return Result.failure(
            ForgeRateLimitException(host, tokenStored, status?.retryAfterSeconds ?: ForgeRateLimitBreaker.remainingSeconds(host)),
        )
    }

    fun close() {
        runCatching { client.close() }
    }

    companion object {
        private val JSON =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
            }
    }
}
