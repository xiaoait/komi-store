package zed.rainxch.core.domain.network

import zed.rainxch.core.domain.model.mirror.MirrorConfig

interface MirrorLatencyProbe {
    suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int>

    // Mirror: onMeasured fires per finished line so a caller timeout still
    // keeps the speeds measured so far instead of discarding all of them.
    suspend fun probeSpeeds(
        mirrors: List<MirrorConfig>,
        onMeasured: suspend (String, Long) -> Unit = { _, _ -> },
    ): Map<String, Long>
}
