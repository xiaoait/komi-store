package zed.rainxch.core.data.network

// Non-2xx answer with the rate-limit headers kept. Callers distinguish
// 429 (and GitHub secondary-limit 403) from a genuine empty result and
// feed retry/reset values into the per-host circuit breaker.
class HttpStatusException(
    val status: Int,
    description: String,
    val retryAfterSeconds: Long? = null,
    val rateLimitResetEpochSeconds: Long? = null,
    val rateLimitRemaining: Int? = null,
) : Exception("HTTP $status: $description")
