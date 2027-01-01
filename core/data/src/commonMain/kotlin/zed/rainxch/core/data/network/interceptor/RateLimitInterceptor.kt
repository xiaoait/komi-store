package zed.rainxch.core.data.network.interceptor

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpClientPlugin
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.http.Headers
import io.ktor.util.AttributeKey
import zed.rainxch.core.data.network.ForgeRateLimitBreaker
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository

class RateLimitInterceptor(
    private val rateLimitRepository: RateLimitRepository,
) {
    class Config {
        var rateLimitRepository: RateLimitRepository? = null
    }

    companion object Plugin : HttpClientPlugin<Config, RateLimitInterceptor> {
        override val key: AttributeKey<RateLimitInterceptor> =
            AttributeKey("RateLimitInterceptor")

        override fun prepare(block: Config.() -> Unit): RateLimitInterceptor {
            val config = Config().apply(block)
            return RateLimitInterceptor(
                rateLimitRepository =
                    requireNotNull(config.rateLimitRepository) {
                        "RateLimitRepository must be provided"
                    },
            )
        }

        override fun install(
            plugin: RateLimitInterceptor,
            scope: HttpClient,
        ) {
            scope.receivePipeline.intercept(HttpReceivePipeline.State) {
                val response = subject

                val isErrorResponse = response.status.value == 403 || response.status.value == 429
                // GitHub secondary limits answer 403 with Retry-After while
                // the primary quota still shows remaining calls. That is a
                // rate limit too, never an empty result.
                val retryAfterSeconds = response.headers["Retry-After"]?.toLongOrNull()
                parseRateLimitFromHeaders(response.headers)?.let { rateLimitInfo ->
                    plugin.rateLimitRepository.updateRateLimit(
                        rateLimitInfo = rateLimitInfo,
                        notifyExhausted = isErrorResponse && rateLimitInfo.isExhausted,
                    )

                    if (isErrorResponse && (rateLimitInfo.isExhausted || retryAfterSeconds != null)) {
                        ForgeRateLimitBreaker.trip(
                            host = "github.com",
                            retryAfterSeconds = retryAfterSeconds,
                            rateLimitResetEpochSeconds = rateLimitInfo.resetTimestamp,
                        )
                        Logger.w {
                            "GitHub: rate limited (${response.status.value}), " +
                                "remaining=${rateLimitInfo.remaining}, retryAfter=$retryAfterSeconds"
                        }
                        throw RateLimitException(rateLimitInfo)
                    }
                }
                if (isErrorResponse && retryAfterSeconds != null) {
                    ForgeRateLimitBreaker.trip("github.com", retryAfterSeconds = retryAfterSeconds)
                    Logger.w { "GitHub: secondary rate limit (${response.status.value}), retryAfter=$retryAfterSeconds" }
                    throw RateLimitException(
                        RateLimitInfo(
                            limit = 0,
                            remaining = 0,
                            resetTimestamp =
                                System.currentTimeMillis() / 1000 + retryAfterSeconds,
                            resource = "core",
                        ),
                    )
                }

                proceedWith(subject)
            }
        }

        private fun parseRateLimitFromHeaders(headers: Headers): RateLimitInfo? {
            return try {
                val limitHeader =
                    headers["X-RateLimit-Limit"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Limit" } }
                val limit =
                    limitHeader.toIntOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Limit: $limitHeader" } }
                val remainingHeader =
                    headers["X-RateLimit-Remaining"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Remaining" } }
                val remaining =
                    remainingHeader.toIntOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Remaining: $remainingHeader" } }
                val resetHeader =
                    headers["X-RateLimit-Reset"]
                        ?: return null.also { Logger.w { "Missing X-RateLimit-Reset" } }
                val reset =
                    resetHeader.toLongOrNull()
                        ?: return null.also { Logger.w { "Malformed X-RateLimit-Reset: $resetHeader" } }
                val resource = headers["X-RateLimit-Resource"] ?: "core"

                RateLimitInfo(limit, remaining, reset, resource)
            } catch (e: Exception) {
                Logger.e(e) { "Failed to parse rate limit headers" }
                null
            }
        }
    }
}
