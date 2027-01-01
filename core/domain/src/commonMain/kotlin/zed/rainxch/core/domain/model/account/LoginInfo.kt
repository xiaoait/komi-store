package zed.rainxch.core.domain.model.account

// loginMethod: "device" / "web" / "pat", null on tokens saved by
// older versions. scope: granted OAuth scopes, null when none returned.
data class LoginInfo(
    val loginMethod: String?,
    val scope: String?,
) {
    val canStar: Boolean
        get() {
            val scopes = scope?.split(',', ' ')?.map { it.trim() } ?: return false
            return "repo" in scopes || "public_repo" in scopes
        }

    val scopeKnownButCannotStar: Boolean
        get() = !scope.isNullOrBlank() && !canStar
}
