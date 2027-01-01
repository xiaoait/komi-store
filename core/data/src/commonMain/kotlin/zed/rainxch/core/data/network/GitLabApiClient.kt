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
import zed.rainxch.core.data.dto.GitLabProjectNetwork
import zed.rainxch.core.data.dto.GitLabReleaseNetwork
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toReleaseNetwork
import zed.rainxch.core.domain.model.error.ForgeAuthException
import zed.rainxch.core.domain.model.error.ForgeNotFoundException
import zed.rainxch.core.domain.model.error.ForgeRateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class GitLabApiClient(
    private val host: String,
    proxyConfig: ProxyConfig = ProxyConfig.System,
    private val hostTokenRepository: HostTokenRepository,
) {
    private val baseUrl: String = "https://$host/api/v4"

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

    // GitLab accepts Bearer (or PRIVATE-TOKEN), not the GitHub `token` scheme the
    // HostTokenInterceptor sends, so the token is read per request and set here
    // instead of installing that interceptor. Reading it per request keeps token
    // edits effective without a restart.
    private suspend fun bearerToken(): String? =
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

    suspend fun getProject(path: String): Result<GitLabProjectNetwork> {
        val token = bearerToken()
        cooldownFailure<GitLabProjectNetwork>("project $path", token != null)?.let { return it }
        return client
            .executeRequest<GitLabProjectNetwork> {
                get("$baseUrl/projects/${encodeProjectPath(path)}") {
                    if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                }
            }.mapRateLimit("project $path", tokenStored = token != null)
    }

    // A 429 is a failed read, never an empty release list. Surface it
    // typed so detail and update check can say so instead of reporting
    // no versions or no update. Anonymous GitLab quota is small, so
    // this is the common case without a token.
    private fun <T> Result<T>.mapRateLimit(
        step: String,
        tokenStored: Boolean,
    ): Result<T> {
        val error = exceptionOrNull() ?: return this
        val message = error.message.orEmpty()
        if (message.contains("HTTP 404")) {
            Logger.w { "GitLab: $step not found (404), host=$host, tokenPresent=$tokenStored" }
            return Result.failure(ForgeNotFoundException(host))
        }
        if (tokenStored && (message.contains("HTTP 401") || message.contains("HTTP 403"))) {
            Logger.w { "GitLab: $step token rejected, host=$host, tokenPresent=true" }
            return Result.failure(ForgeAuthException(host))
        }
        if (!message.contains("HTTP 429")) return this
        val status = error as? HttpStatusException
        if (!tokenStored) {
            ForgeRateLimitBreaker.trip(host, status?.retryAfterSeconds, status?.rateLimitResetEpochSeconds)
        }
        Logger.w {
            "GitLab: $step rate limited (429), tokenStored=$tokenStored, " +
                "remaining=${status?.rateLimitRemaining}, retryAfter=${status?.retryAfterSeconds}"
        }
        return Result.failure(
            ForgeRateLimitException(host, tokenStored, status?.retryAfterSeconds ?: ForgeRateLimitBreaker.remainingSeconds(host)),
        )
    }

    private fun <T> cooldownFailure(
        step: String,
        tokenStored: Boolean,
    ): Result<T>? =
        // Tokened calls carry their own quota and skip the anonymous
        // cooldown entirely.
        if (tokenStored) {
            null
        } else {
            ForgeRateLimitBreaker.remainingSeconds(host)?.let { remaining ->
                Logger.d { "GitLab: $step skipped, rate-limit cooldown ${remaining}s left" }
                Result.failure(ForgeRateLimitException(host, tokenStored, remaining))
            }
        }

    suspend fun getReleases(
        path: String,
        perPage: Int = 50,
    ): Result<List<ReleaseNetwork>> {
        val token = bearerToken()
        cooldownFailure<List<ReleaseNetwork>>("releases $path", token != null)?.let { return it }
        return client
            .executeRequest<List<GitLabReleaseNetwork>> {
                get("$baseUrl/projects/${encodeProjectPath(path)}/releases") {
                    if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                    parameter("per_page", perPage)
                }
            }.map { releases ->
                val projectWebUrl = "https://$host/$path"
                releases
                    .filterNot { it.upcomingRelease == true }
                    .map { it.toReleaseNetwork(projectWebUrl) }
            }.mapRateLimit("releases $path", tokenStored = token != null)
    }

    // Most-starred public projects under a topic, used to mix GitLab apps
    // into the Discover feed, whose backend lists are GitHub-only.
    suspend fun listProjectsByTopic(
        topic: String,
        perPage: Int,
    ): Result<List<GitLabProjectNetwork>> {
        val token = bearerToken()
        return client.executeRequest {
            get("$baseUrl/projects") {
                if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                parameter("topic", topic)
                parameter("order_by", "star_count")
                parameter("sort", "desc")
                parameter("per_page", perPage)
                parameter("visibility", "public")
            }
        }
    }

    // With a token the global search does full-text matching; without one only the
    // project listing's substring match is available, and a rejected token falls
    // back to the anonymous listing instead of failing the search outright.
    suspend fun searchRepositories(
        query: String,
        page: Int = 1,
        perPage: Int = 30,
    ): Result<List<GitLabProjectNetwork>> {
        val token = bearerToken()
        cooldownFailure<List<GitLabProjectNetwork>>("search", token != null)?.let { return it }
        if (token == null) {
            return searchProjects(query, page, perPage, token = null)
                .mapRateLimit("search", tokenStored = false)
        }
        val global = searchGlobal(query, page, perPage, token)
        if (global.isSuccess) return global
        if (global
                .exceptionOrNull()
                ?.message
                .orEmpty()
                .contains("HTTP 429")
        ) {
            return global.mapRateLimit("search", tokenStored = true)
        }
        return searchProjects(query, page, perPage, token = null)
            .mapRateLimit("search", tokenStored = true)
    }

    private suspend fun searchProjects(
        query: String,
        page: Int,
        perPage: Int,
        token: String?,
    ): Result<List<GitLabProjectNetwork>> =
        client.executeRequest {
            get("$baseUrl/projects") {
                if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                parameter("search", query)
                parameter("per_page", perPage)
                parameter("page", page)
                parameter("order_by", "star_count")
                parameter("sort", "desc")
            }
        }

    private suspend fun searchGlobal(
        query: String,
        page: Int,
        perPage: Int,
        token: String,
    ): Result<List<GitLabProjectNetwork>> =
        client.executeRequest {
            get("$baseUrl/search") {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("scope", "projects")
                parameter("search", query)
                parameter("per_page", perPage)
                parameter("page", page)
            }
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

        // A project path is group/project (possibly nested); the slash must be
        // percent-encoded or the API reads it as a path separator. Path segments
        // are otherwise URL-safe characters.
        private fun encodeProjectPath(path: String): String = path.replace("/", "%2F")
    }
}
