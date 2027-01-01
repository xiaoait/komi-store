package zed.rainxch.core.domain.system

interface ExternalAppScanner {
    suspend fun isPermissionGranted(): Boolean

    suspend fun visiblePackageCountEstimate(): VisiblePackageEstimate

    suspend fun snapshot(): List<ExternalAppCandidate>

    // Enumeration of a thousand plus apps takes a while, so progress is
    // reported as checked of total from the first chunk instead of leaving
    // the scan screen stuck at zero. Store installed apps stay excluded
    // unless includeStoreApps is on; system apps always stay excluded.
    suspend fun snapshot(
        includeStoreApps: Boolean,
        onProgress: (checked: Int, total: Int) -> Unit,
    ): List<ExternalAppCandidate> {
        val candidates = snapshot()
        onProgress(candidates.size, candidates.size)
        return candidates
    }

    suspend fun snapshotSingle(packageName: String): ExternalAppCandidate?
}
