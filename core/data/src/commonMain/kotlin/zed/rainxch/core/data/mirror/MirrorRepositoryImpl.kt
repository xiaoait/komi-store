package zed.rainxch.core.data.mirror

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Instant
import zed.rainxch.core.data.dto.MirrorEntry
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.secure.MigrationEntry
import zed.rainxch.core.data.secure.SettingKey
import zed.rainxch.core.data.secure.SettingType
import zed.rainxch.core.data.secure.exportSettings
import zed.rainxch.core.data.secure.importSettings
import zed.rainxch.core.data.secure.migrateDataStoreToKSafe
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.mirror.MirrorRemoved
import zed.rainxch.core.domain.model.mirror.MirrorSpeedRecord
import zed.rainxch.core.domain.model.mirror.NetworkKind
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

class MirrorRepositoryImpl(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val apiClient: MirrorApiClient,
    private val latencyProbe: MirrorLatencyProbe,
    appScope: CoroutineScope,
) : MirrorRepository {
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheTtlMs = 60L * 60 * 1000

    private val _catalog = MutableStateFlow<List<MirrorConfig>>(emptyList())
    private val _measuredLatencies = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val _speedRecords = MutableStateFlow<List<MirrorSpeedRecord>>(emptyList())
    private val _removedNotices = MutableSharedFlow<MirrorRemoved>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val migrationDeferred = CompletableDeferred<Unit>()
    private val catalogLoaded = CompletableDeferred<Unit>()

    init {
        appScope.launch {
            runCatching {
                migrateDataStoreToKSafe(
                    legacy = legacyDataStore,
                    ksafe = ksafe,
                    markerKey = MIGRATION_MARKER,
                    entries = listOf(
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_preferred_id"),
                            ksafeKey = K_PREFERRED
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_custom_template"),
                            ksafeKey = K_CUSTOM_TEMPLATE
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_cached_list_json"),
                            ksafeKey = K_CACHED_JSON
                        ),
                        MigrationEntry(
                            legacyKey = longPreferencesKey("mirror_cached_list_at"),
                            ksafeKey = K_CACHED_AT
                        ),
                    ),
                )
            }
            migrationDeferred.complete(Unit)
            _catalog.value = readCachedCatalogOrBundled()
            _speedRecords.value = readSpeedRecords()
            catalogLoaded.complete(Unit)
            val cachedAt = runCatching { ksafe.safeGet(K_CACHED_AT, 0L) }.getOrDefault(0L)
            if (Clock.System.now().toEpochMilliseconds() - cachedAt > cacheTtlMs) {
                refreshCatalog()
            }
        }
    }

    override fun observeCatalog(): Flow<List<MirrorConfig>> = _catalog.asStateFlow()

    override suspend fun refreshCatalog(): Result<Unit> =
        apiClient
            .fetchList()
            .onSuccess { response ->
                val configs = response.mirrors.map { it.toDomain() }.mergedWithBundled()
                val previousCatalog = _catalog.value
                _catalog.value = configs
                ksafe.safePut(
                    K_CACHED_JSON,
                    json.encodeToString(MirrorListResponse.serializer(), response)
                )
                ksafe.safePut(K_CACHED_AT, Clock.System.now().toEpochMilliseconds())
                checkSelectedMirrorStillExists(fresh = configs, previous = previousCatalog)
            }.map { }

    override fun observePreference(): Flow<MirrorPreference> = flow {
        migrationDeferred.await()
        emitAll(
            combine(
                ksafe.safeGetFlow(K_PREFERRED, DIRECT_MIRROR_ID),
                ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""),
            ) { id, template ->
                when (id) {
                    DIRECT_MIRROR_ID -> MirrorPreference.Direct
                    CUSTOM_MIRROR_ID_SENTINEL ->
                        if (template.isBlank()) MirrorPreference.Direct else MirrorPreference.Custom(
                            template
                        )

                    else -> MirrorPreference.Selected(id)
                }
            },
        )
    }

    override suspend fun setPreference(pref: MirrorPreference) {
        migrationDeferred.await()
        when (pref) {
            MirrorPreference.Direct -> {
                ksafe.safePut(K_PREFERRED, DIRECT_MIRROR_ID)
                ksafe.safeDelete(K_CUSTOM_TEMPLATE)
            }

            is MirrorPreference.Selected -> {
                ksafe.safePut(K_PREFERRED, pref.id)
                ksafe.safeDelete(K_CUSTOM_TEMPLATE)
            }

            is MirrorPreference.Custom -> {
                ksafe.safePut(K_PREFERRED, CUSTOM_MIRROR_ID_SENTINEL)
                ksafe.safePut(K_CUSTOM_TEMPLATE, pref.template)
            }
        }
    }

    override fun observeMeasuredLatencies(): Flow<Map<String, Int>> = _measuredLatencies.asStateFlow()

    override suspend fun measureLatencies(): Result<Map<String, Int>> =
        try {
            catalogLoaded.await()
            val measured = latencyProbe.probe(_catalog.value)
            _measuredLatencies.value = measured
            Result.success(measured)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }


    override fun observeAutoMode(): Flow<Boolean> = flow {
        migrationDeferred.await()
        emitAll(ksafe.safeGetFlow(K_AUTO_MODE, true))
    }

    override suspend fun setAutoMode(enabled: Boolean) {
        migrationDeferred.await()
        ksafe.safePut(K_AUTO_MODE, enabled)
    }

    override fun observeSpeedRecords(): Flow<List<MirrorSpeedRecord>> = _speedRecords.asStateFlow()

    override suspend fun recordSpeed(record: MirrorSpeedRecord) {
        migrationDeferred.await()
        val updated = _speedRecords.value
            .filterNot { it.mirrorId == record.mirrorId && it.network == record.network } + record
        _speedRecords.value = updated
        persistSpeedRecords(updated)
    }

    override suspend fun measureSpeeds(network: NetworkKind): Result<Map<String, Long>> =
        try {
            catalogLoaded.await()
            val measured =
                latencyProbe.probeSpeeds(_catalog.value) { id, bps ->
                    recordSpeed(
                        MirrorSpeedRecord(
                            id,
                            network,
                            bps,
                            Clock.System.now().toEpochMilliseconds(),
                        ),
                    )
                }
            // Mirror: lines that did not answer get a zero record so the
            // picker can say unavailable instead of showing a bare unknown.
            val now = Clock.System.now().toEpochMilliseconds()
            _catalog.value
                .filter { it.id !in measured && TrafficKind.RELEASE_ASSET in it.trafficKinds }
                .forEach { mirror ->
                    recordSpeed(MirrorSpeedRecord(mirror.id, network, 0L, now))
                }
            Result.success(measured)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    override fun observeMaxConcurrentDownloads(): Flow<Int> = flow {
        migrationDeferred.await()
        // Download: two packages at once on slow direct mirrors halve each
        // other and both crawl. In automatic mode the effective limit is 1
        // until the user explicitly picks a value in the mirror page; an
        // explicit pick is always honoured.
        emitAll(
            combine(
                ksafe.safeGetFlow(K_MAX_CONCURRENT, DEFAULT_MAX_CONCURRENT),
                ksafe.safeGetFlow(K_MAX_CONCURRENT_EXPLICIT, false),
                ksafe.safeGetFlow(K_AUTO_MODE, true),
            ) { stored, explicit, auto ->
                if (auto && !explicit) 1 else stored.coerceIn(1, 4)
            },
        )
    }

    override suspend fun setMaxConcurrentDownloads(count: Int) {
        migrationDeferred.await()
        ksafe.safePut(K_MAX_CONCURRENT, count.coerceIn(1, 4))
        ksafe.safePut(K_MAX_CONCURRENT_EXPLICIT, true)
    }

    override fun observeSegmentThreads(): Flow<Int> = flow {
        migrationDeferred.await()
        emitAll(ksafe.safeGetFlow(K_SEGMENT_THREADS, 0).map { it.coerceIn(0, 16) })
    }

    override suspend fun setSegmentThreads(count: Int) {
        migrationDeferred.await()
        ksafe.safePut(K_SEGMENT_THREADS, count.coerceIn(0, 16))
    }

    override fun observeRaceMode(): Flow<Boolean> = flow {
        migrationDeferred.await()
        emitAll(ksafe.safeGetFlow(K_RACE_MODE, true))
    }

    override suspend fun setRaceMode(enabled: Boolean) {
        migrationDeferred.await()
        ksafe.safePut(K_RACE_MODE, enabled)
    }

    private suspend fun readSpeedRecords(): List<MirrorSpeedRecord> {
        val raw = runCatching { ksafe.safeGet(K_SPEED_RECORDS, "") }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<StoredSpeedRecord>>(raw).map {
                MirrorSpeedRecord(
                    mirrorId = it.mirrorId,
                    network = runCatching { NetworkKind.valueOf(it.network) }
                        .getOrDefault(NetworkKind.OTHER),
                    bytesPerSecond = it.bytesPerSecond,
                    measuredAtMs = it.measuredAtMs,
                )
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun persistSpeedRecords(records: List<MirrorSpeedRecord>) {
        val stored = records.map {
            StoredSpeedRecord(it.mirrorId, it.network.name, it.bytesPerSecond, it.measuredAtMs)
        }
        runCatching {
            ksafe.safePut(K_SPEED_RECORDS, json.encodeToString(stored))
        }
    }

    override fun observeRemovedNotices(): Flow<MirrorRemoved> = _removedNotices.asSharedFlow()

    // Only the preference migrates; the cached catalog is rebuilt on the
    // other install.
    override suspend fun exportSettings(): Map<String, JsonElement> {
        migrationDeferred.await()
        return ksafe.exportSettings(SETTING_KEYS)
    }

    override suspend fun importSettings(settings: Map<String, JsonElement>) {
        migrationDeferred.await()
        ksafe.importSettings(SETTING_KEYS, settings)
    }

    private suspend fun readCachedCatalogOrBundled(): List<MirrorConfig> {
        val cachedJson = runCatching {
            ksafe.safeGet(key = K_CACHED_JSON, defaultValue = "")
        }.getOrDefault("")

        return if (cachedJson.isBlank()) {
            BundledMirrors.ALL.sortedBy { it.status.ordinal }
        } else {
            runCatching {
                json.decodeFromString(
                    deserializer = MirrorListResponse.serializer(),
                    string = cachedJson
                ).mirrors
                    .map { it.toDomain() }
                    .sortedBy { it.status.ordinal }
                    .mergedWithBundled()
            }.getOrElse { BundledMirrors.ALL.sortedBy { it.status.ordinal } }
        }
    }

    private suspend fun checkSelectedMirrorStillExists(
        fresh: List<MirrorConfig>,
        previous: List<MirrorConfig>,
    ) {
        val pref = observePreference().first()
        if (pref !is MirrorPreference.Selected) return
        val match = fresh.firstOrNull { it.id == pref.id }
        if (match == null) {
            val previousName = previous.firstOrNull { it.id == pref.id }?.name ?: pref.id
            setPreference(MirrorPreference.Direct)
            _removedNotices.tryEmit(MirrorRemoved(displayName = previousName))
        }
    }

    private fun MirrorEntry.toDomain(): MirrorConfig =
        MirrorConfig(
            id = id,
            name = name,
            urlTemplate = urlTemplate,
            type = when (type) {
                "official" -> MirrorType.OFFICIAL
                else -> MirrorType.COMMUNITY
            },
            status = when (status) {
                "ok" -> MirrorStatus.OK
                "degraded" -> MirrorStatus.DEGRADED
                "down" -> MirrorStatus.DOWN
                else -> MirrorStatus.UNKNOWN
            },
            latencyMs = latencyMs,
            lastCheckedAt = lastCheckedAt?.let { runCatching { Instant.parse(it) }.getOrNull() },
            trafficKinds = trafficKinds
                ?.mapNotNull { TrafficKind.fromWire(it) }
                ?.toSet()
                ?.ifEmpty { null }
                ?: setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE),
        )

    private companion object {
        const val MIGRATION_MARKER = "__migrated_mirror_v1__"
        const val K_PREFERRED = "mirror_preferred_id"
        const val K_CUSTOM_TEMPLATE = "mirror_custom_template"
        const val K_CACHED_JSON = "mirror_cached_list_json"
        const val K_CACHED_AT = "mirror_cached_list_at"
        const val DIRECT_MIRROR_ID = "direct"
        const val CUSTOM_MIRROR_ID_SENTINEL = "__custom__"
        const val K_AUTO_MODE = "mirror_auto_mode"
        const val K_SPEED_RECORDS = "mirror_speed_records"
        const val K_MAX_CONCURRENT = "download_max_concurrent"
        const val K_MAX_CONCURRENT_EXPLICIT = "download_max_concurrent_explicit"
        const val K_SEGMENT_THREADS = "download_segment_threads"
        const val K_RACE_MODE = "mirror_race_mode"
        const val DEFAULT_MAX_CONCURRENT = 1

        private val SETTING_KEYS =
            listOf(
                SettingKey(K_PREFERRED, SettingType.STRING),
                SettingKey(K_CUSTOM_TEMPLATE, SettingType.STRING),
                SettingKey(K_AUTO_MODE, SettingType.BOOLEAN),
                SettingKey(K_MAX_CONCURRENT, SettingType.INT),
                SettingKey(K_MAX_CONCURRENT_EXPLICIT, SettingType.BOOLEAN),
                SettingKey(K_SEGMENT_THREADS, SettingType.INT),
                SettingKey(K_RACE_MODE, SettingType.BOOLEAN),
            )
    }
}

// The backend catalog can leave out Direct, and the picker only offers what the catalog lists.
internal fun List<MirrorConfig>.withBundledDirect(): List<MirrorConfig> =
    if (any { it.id == "direct" }) {
        this
    } else {
        BundledMirrors.ALL.filter { it.id == "direct" } + this
    }

@Serializable
private data class StoredSpeedRecord(
    val mirrorId: String,
    val network: String,
    val bytesPerSecond: Long,
    val measuredAtMs: Long,
)

// Mirror: backend catalog may still list lines that died on the user device;
// drop those ids and union in bundled lines the backend does not know yet.
internal fun List<MirrorConfig>.mergedWithBundled(): List<MirrorConfig> {
    val dead = setOf("ghfast_top", "moeyy_xyz", "ghps_cc", "gh_99988866_xyz")
    val kept = filterNot { it.id in dead }
    val known = kept.map { it.id }.toSet()
    return (kept + BundledMirrors.ALL.filterNot { it.id in known }).withBundledDirect()
}
