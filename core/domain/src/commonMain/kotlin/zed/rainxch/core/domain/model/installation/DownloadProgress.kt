package zed.rainxch.core.domain.model.installation

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val percent: Int?,
    val speedBytesPerSecond: Long = 0L,
    val etaSeconds: Long? = null,
    val lineName: String? = null,
)
