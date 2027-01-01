package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.repository.DataMigrationRepository

// Desktop keeps its data in a plain app-data directory that survives
// reinstalls, so there is nothing to migrate; the settings rows are hidden
// there and these are never called.
class DesktopDataMigrationRepository : DataMigrationRepository {
    override suspend fun exportTo(targetDocument: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Migration is Android-only"))

    override suspend fun importFrom(sourceDocument: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Migration is Android-only"))
}
