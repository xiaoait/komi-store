package zed.rainxch.core.domain.model.error

// A forge answered 429. Anonymous calls on some forges share one robot
// account quota, so this is a failure to read releases, never proof that
// a repo has none. tokenStored tells the UI whether suggesting a token
// would help: with a token stored the quota is already the user's own.
class ForgeRateLimitException(
    val host: String,
    val tokenStored: Boolean,
    val retryAfterSeconds: Long? = null,
) : Exception("Rate limited by $host (429)")
