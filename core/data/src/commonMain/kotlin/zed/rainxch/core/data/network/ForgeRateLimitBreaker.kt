package zed.rainxch.core.data.network

import co.touchlab.kermit.Logger
import java.util.concurrent.ConcurrentHashMap

// Per-host circuit breaker for forge rate limits. After a 429, calls to
// that host fail fast locally for a cooldown instead of burning more of
// an exhausted quota. Retry-After and rate-limit reset headers win when
// present; otherwise the cooldown is ten minutes.
object ForgeRateLimitBreaker {
    private const val DEFAULT_COOLDOWN_SECONDS = 600L
    private const val MIN_COOLDOWN_SECONDS = 30L
    private const val MAX_COOLDOWN_SECONDS = 3600L

    private val coolingUntilMs = ConcurrentHashMap<String, Long>()

    fun trip(
        host: String,
        retryAfterSeconds: Long? = null,
        rateLimitResetEpochSeconds: Long? = null,
    ) {
        val nowMs = System.currentTimeMillis()
        val fromReset =
            rateLimitResetEpochSeconds
                ?.let { it * 1000 - nowMs }
                ?.takeIf { it > 0 }
                ?.div(1000)
        val cooldownSeconds =
            (retryAfterSeconds ?: fromReset ?: DEFAULT_COOLDOWN_SECONDS)
                .coerceIn(MIN_COOLDOWN_SECONDS, MAX_COOLDOWN_SECONDS)
        coolingUntilMs[host] = nowMs + cooldownSeconds * 1000
        Logger.w { "RateLimitBreaker: $host cooling down for ${cooldownSeconds}s" }
    }

    fun remainingSeconds(host: String): Long? {
        val until = coolingUntilMs[host] ?: return null
        val remainingMs = until - System.currentTimeMillis()
        if (remainingMs <= 0) {
            coolingUntilMs.remove(host, until)
            return null
        }
        return (remainingMs + 999) / 1000
    }

    fun isCoolingDown(host: String): Boolean = remainingSeconds(host) != null

    // The cooldown guards the shared anonymous quota only. A stored
    // token carries its own quota, so tokened calls are never blocked
    // by a cooldown earned anonymously.
    fun remainingSeconds(
        host: String,
        tokenStored: Boolean,
    ): Long? = if (tokenStored) null else remainingSeconds(host)

    // A fresh token brings its own quota, so a cooldown earned anonymously
    // must not keep blocking calls after the user adds one.
    fun clear(host: String) {
        if (coolingUntilMs.remove(host) != null) {
            Logger.d { "RateLimitBreaker: $host cooldown cleared" }
        }
    }
}
