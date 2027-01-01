package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorRemoved
import zed.rainxch.core.domain.model.mirror.MirrorSpeedRecord
import zed.rainxch.core.domain.model.mirror.NetworkKind

interface MirrorRepository {
    fun observeCatalog(): Flow<List<MirrorConfig>>

    suspend fun refreshCatalog(): Result<Unit>

    fun observePreference(): Flow<MirrorPreference>

    suspend fun setPreference(pref: MirrorPreference)

    fun observeMeasuredLatencies(): Flow<Map<String, Int>>

    suspend fun measureLatencies(): Result<Map<String, Int>>

    fun observeRemovedNotices(): Flow<MirrorRemoved>

    fun observeAutoMode(): Flow<Boolean>

    suspend fun setAutoMode(enabled: Boolean)

    fun observeSpeedRecords(): Flow<List<MirrorSpeedRecord>>

    suspend fun recordSpeed(record: MirrorSpeedRecord)

    suspend fun measureSpeeds(network: NetworkKind): Result<Map<String, Long>>

    fun observeMaxConcurrentDownloads(): Flow<Int>

    suspend fun setMaxConcurrentDownloads(count: Int)

    // 0 means auto; 1..16 is a fixed segment thread count.
    fun observeSegmentThreads(): Flow<Int>

    suspend fun setSegmentThreads(count: Int)

    fun observeRaceMode(): Flow<Boolean>

    suspend fun setRaceMode(enabled: Boolean)

    suspend fun exportSettings(): Map<String, JsonElement>

    suspend fun importSettings(settings: Map<String, JsonElement>)
}
