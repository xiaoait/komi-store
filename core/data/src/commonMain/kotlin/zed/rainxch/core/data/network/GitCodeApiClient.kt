package zed.rainxch.core.data.network

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.dto.GitCodeProjectNetwork
import zed.rainxch.core.data.dto.GitCodeReleaseNetwork
import zed.rainxch.core.data.dto.GitCodeSearchResponse
import zed.rainxch.core.data.dto.GitCodeUserNetwork
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toReleaseNetwork
import zed.rainxch.core.domain.model.error.ForgeAuthException
import zed.rainxch.core.domain.model.error.ForgeNotFoundException
import zed.rainxch.core.domain.model.error.ForgeRateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class GitCodeApiClient(
    private val host: String,
    proxyConfig: ProxyConfig = ProxyConfig.System,
    private val hostTokenRepository: HostTokenRepository,
) {
    // Canonical web host is gitcode.com and the API lives on its api
    // subdomain; AtomGit shares the backend and never gets its own client.
    private val baseUrl: String = "https://api.$host/api/v5"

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

    // GitCode takes Bearer, not the GitHub `token` scheme, so the token is
    // read per request and set here; reading it per request keeps token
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

    // AtomGit documents three equivalent token transports (Bearer,
    // PRIVATE-TOKEN header, access_token query) on two equivalent API
    // hosts (api.gitcode.com, api.atomgit.com), yet a classic token that
    // validates fine on /user can still be rejected on releases with
    // Bearer. A tokened 401/403 therefore walks every transport before
    // the token is declared rejected, and the transport that works is
    // remembered for later requests. Anonymous is the last resort; its
    // 429 means the shared quota is the real blocker, not the token.
    private enum class TokenTransport {
        BEARER,
        PRIVATE_TOKEN,
        QUERY,
        ALT_HOST_BEARER,
        ANONYMOUS,
    }

    private class Attempt(
        val transport: TokenTransport,
        val apiHost: String,
        val token: String?,
    ) {
        val baseUrl: String = "https://api.$apiHost/api/v5"
    }

    @Volatile
    private var workingTransport: TokenTransport? = null

    private fun HttpRequestBuilder.applyAuth(attempt: Attempt) {
        val token = attempt.token ?: return
        if (attempt.transport == TokenTransport.PRIVATE_TOKEN) {
            header("PRIVATE-TOKEN", token)
        } else if (attempt.transport == TokenTransport.QUERY) {
            parameter("access_token", token)
        } else if (attempt.transport != TokenTransport.ANONYMOUS) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }

    // Once a transport is remembered, only it and anonymous are
    // tried. Walking the full matrix on every repo specific
    // rejection spent five requests to reach the same answer.
    private fun attempts(token: String?): List<Attempt> {
        if (token == null) return listOf(Attempt(TokenTransport.ANONYMOUS, host, null))
        val altHost = if (host == "gitcode.com") "atomgit.com" else "gitcode.com"
        val remembered = workingTransport
        val tokenAttempts =
            if (remembered != null) {
                listOf(
                    Attempt(
                        remembered,
                        if (remembered == TokenTransport.ALT_HOST_BEARER) altHost else host,
                        token,
                    ),
                )
            } else {
                listOf(
                    Attempt(TokenTransport.BEARER, host, token),
                    Attempt(TokenTransport.PRIVATE_TOKEN, host, token),
                    Attempt(TokenTransport.QUERY, host, token),
                    Attempt(TokenTransport.ALT_HOST_BEARER, altHost, token),
                )
            }
        return tokenAttempts + Attempt(TokenTransport.ANONYMOUS, host, null)
    }

    private fun Result<*>.isAuthRejection(): Boolean {
        val message = exceptionOrNull()?.message.orEmpty()
        return message.contains("HTTP 401") || message.contains("HTTP 403")
    }

    private suspend fun <T> executeWithTokenFallback(
        step: String,
        block: suspend (Attempt) -> Result<T>,
    ): Result<T> {
        val token = bearerToken()
        // The breaker guards the shared anonymous quota only. A stored
        // token carries its own quota and must never be blocked by a
        // cooldown earned anonymously.
        if (token == null) {
            ForgeRateLimitBreaker.remainingSeconds(host, tokenStored = false)?.let { remaining ->
                Logger.d { "GitCode: $step skipped, rate-limit cooldown ${remaining}s left" }
                return Result.failure(ForgeRateLimitException(host, false, remaining))
            }
        }
        var lastAuthFailure: Result<T>? = null
        for (attempt in attempts(token)) {
            val result = block(attempt)
            if (result.isSuccess) {
                if (attempt.token != null && workingTransport != attempt.transport) {
                    workingTransport = attempt.transport
                    Logger.d {
                        "GitCode: $step succeeded via transport=${attempt.transport} apiHost=${attempt.apiHost}"
                    }
                }
                return result.mapRateLimit(step, tokenStored = token != null)
            }
            if (!result.isAuthRejection()) {
                // 404, 429 and network failures are not transport
                // problems; retrying other transports cannot fix them.
                // When a stored token was rejected on every transport,
                // the anonymous fallback outcome (often the shared
                // quota 429) must not mask that: the user has a token,
                // so an add token hint and a 600s anonymous cooldown
                // would both be wrong. Surface token rejected instead.
                if (attempt.transport == TokenTransport.ANONYMOUS && lastAuthFailure != null) {
                    Logger.w {
                        "GitCode: $step token rejected on every transport, " +
                            "host=$host tokenPresent=true transport=ANONYMOUS " +
                            "status=${result.exceptionOrNull()?.message} " +
                            "breaker=${ForgeRateLimitBreaker.remainingSeconds(host)}"
                    }
                    return Result.failure(ForgeAuthException(host))
                }
                Logger.d {
                    "GitCode: $step host=$host tokenPresent=${token != null} " +
                        "transport=${attempt.transport} " +
                        "status=${result.exceptionOrNull()?.message} " +
                        "breaker=${ForgeRateLimitBreaker.remainingSeconds(host, token != null)}"
                }
                return result.mapRateLimit(step, tokenStored = token != null)
            }
            Logger.w {
                "GitCode: $step auth rejected via transport=${attempt.transport} " +
                    "apiHost=${attempt.apiHost}, trying next transport"
            }
            lastAuthFailure = result
        }
        Logger.w { "GitCode: $step token rejected on every transport, host=$host" }
        return Result.failure(ForgeAuthException(host))
    }

    // Anonymous GitCode calls share one robot account quota. When it is
    // exhausted the releases endpoint answers 429 while search still
    // works, so callers must see a typed rate limit instead of an empty
    // release list that reads as "no versions published".
    private fun <T> Result<T>.mapRateLimit(
        step: String,
        tokenStored: Boolean,
    ): Result<T> {
        val error = exceptionOrNull() ?: return this
        val message = error.message.orEmpty()
        if (message.contains("HTTP 404")) {
            Logger.w { "GitCode: $step not found (404), host=$host, tokenPresent=$tokenStored" }
            return Result.failure(ForgeNotFoundException(host))
        }
        if (tokenStored && (message.contains("HTTP 401") || message.contains("HTTP 403"))) {
            Logger.w { "GitCode: $step token rejected, host=$host, tokenPresent=true" }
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
            "GitCode: $step rate limited (429), tokenStored=$tokenStored, " +
                "remaining=${status?.rateLimitRemaining}, retryAfter=${status?.retryAfterSeconds}"
        }
        return Result.failure(
            ForgeRateLimitException(host, tokenStored, status?.retryAfterSeconds ?: ForgeRateLimitBreaker.remainingSeconds(host)),
        )
    }

    suspend fun searchRepositories(
        query: String,
        page: Int = 1,
        perPage: Int = 30,
    ): Result<List<GitCodeProjectNetwork>> =
        executeWithTokenFallback("search") { attempt ->
            client
                .executeRequest<GitCodeSearchResponse> {
                    get("${attempt.baseUrl}/search") {
                        applyAuth(attempt)
                        parameter("type", "repo")
                        parameter("q", query)
                        parameter("p", page)
                        parameter("pp", perPage)
                    }
                }.map { it.content }
        }

    // The repo detail endpoint requires auth, so the project record comes
    // from the anonymous search index instead: an owner/repo query returns
    // the exact project, and only an exact path match is accepted.
    suspend fun getProject(
        owner: String,
        repo: String,
    ): Result<GitCodeProjectNetwork> {
        val wanted = "$owner/$repo"
        val found =
            searchRepositories(query = wanted, page = 1, perPage = 10)
                .map { projects ->
                    projects.firstOrNull {
                        it.pathWithNamespace.equals(wanted, ignoreCase = true)
                    }
                }
        return found.fold(
            onSuccess = { project ->
                if (project != null) {
                    Result.success(project)
                } else {
                    Logger.w { "GitCode: project lookup found no exact match for $wanted" }
                    Result.failure(Exception("GitCode project not found: $wanted"))
                }
            },
            onFailure = { error ->
                Logger.w { "GitCode: project lookup failed for $wanted: ${error.message}" }
                Result.failure(error)
            },
        )
    }

    suspend fun getReleases(
        owner: String,
        repo: String,
        perPage: Int = 50,
    ): Result<List<ReleaseNetwork>> =
        executeWithTokenFallback("releases $owner/$repo") { attempt ->
            client
                .executeRequest<List<GitCodeReleaseNetwork>> {
                    get("${attempt.baseUrl}/repos/$owner/$repo/releases") {
                        applyAuth(attempt)
                    }
                }.map { releases ->
                    val projectWebUrl = "https://$host/$owner/$repo"
                    releases
                        .take(perPage)
                        .map { it.toReleaseNetwork(projectWebUrl) }
                }
        }

    // Search index rows carry no owner avatar, but the user endpoint does.
    // The platform default avatar (avatars/data.png) is reported as null so
    // the letter avatar fallback wins over a generic placeholder image.
    suspend fun getUserAvatarUrl(username: String): Result<String?> =
        executeWithTokenFallback("user avatar $username") { attempt ->
            client
                .executeRequest<GitCodeUserNetwork> {
                    get("${attempt.baseUrl}/users/$username") {
                        applyAuth(attempt)
                    }
                }.map { user ->
                    user.avatarUrl
                        ?.takeIf { it.isNotBlank() && !it.endsWith("avatars/data.png") }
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
    }
}
