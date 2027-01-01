package zed.rainxch.core.domain.repository

// Moves the whole app state between installs whose package names differ,
// where the platform gives each install its own private storage. The
// document is addressed by its string form so the domain stays free of
// platform URI types. Import replaces local data and restarts the process
// on success; it never returns normally in that case.
interface DataMigrationRepository {
    suspend fun exportTo(targetDocument: String): Result<Unit>

    suspend fun importFrom(sourceDocument: String): Result<Unit>
}
