package zed.rainxch.core.domain.model.error

// Star toggle failures stay typed so the UI shows a plain localised reason
// instead of a raw status description, which can be empty.
sealed class StarUpdateException : Exception() {
    class AuthRequired : StarUpdateException()

    class PermissionDenied : StarUpdateException()

    class RateLimited : StarUpdateException()

    class NotFound : StarUpdateException()

    class Server(
        val statusCode: Int,
    ) : StarUpdateException()

    class Network : StarUpdateException()
}
