package zed.rainxch.core.domain.model.error

// The stored token was rejected (401/403). Distinct from a rate limit:
// retrying anonymously may work for public data, but the user should
// check the token scopes (user read plus project read) in Settings.
class ForgeAuthException(
    val host: String,
) : Exception("Token rejected by $host")

// The forge answered 404 for the repo or its releases. The index entry
// is stale, the repo was renamed or deleted, or it has no releases
// endpoint content. Never a generic load failure.
class ForgeNotFoundException(
    val host: String,
) : Exception("Not found on $host (404)")
