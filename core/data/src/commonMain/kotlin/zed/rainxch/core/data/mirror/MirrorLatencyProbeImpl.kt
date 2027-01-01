package zed.rainxch.core.data.mirror

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import kotlin.time.TimeSource

class MirrorLatencyProbeImpl(
    private val client: HttpClient,
) : MirrorLatencyProbe {
    override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> {
        val targets = probeTargets(mirrors)
        if (targets.isEmpty()) return emptyMap()

        val gate = Semaphore(MAX_PARALLEL_PROBES)
        return coroutineScope {
            targets
                .map { (id, url) ->
                    async {
                        gate.withPermit { id to bestOfTwo(url) }
                    }
                }.awaitAll()
                .mapNotNull { (id, latencyMs) -> latencyMs?.let { id to it } }
                .toMap()
        }
    }

    override suspend fun probeSpeeds(
        mirrors: List<MirrorConfig>,
        onMeasured: suspend (String, Long) -> Unit,
    ): Map<String, Long> {
        val targets =
            mirrors
                .filter { TrafficKind.RELEASE_ASSET in it.trafficKinds }
                .mapNotNull { mirror ->
                    val template = mirror.urlTemplate
                    val url =
                        if (template == null) {
                            SPEED_PROBE_URL
                        } else {
                            MirrorRewriter.applyTemplate(template, SPEED_PROBE_URL)
                        }
                    url?.let { mirror.id to it }
                }
        if (targets.isEmpty()) return emptyMap()
        val gate = Semaphore(MAX_PARALLEL_SPEED_PROBES)
        val measured = java.util.concurrent.ConcurrentHashMap<String, Long>()
        // Mirror: hard total cap. Slow lines in direct networks used to drag
        // one measure round to ~40s; finished lines are already recorded
        // through onMeasured, the rest count as unavailable this round.
        withTimeoutOrNull(SPEED_TOTAL_TIMEOUT_MS) {
            coroutineScope {
                targets
                    .map { (id, url) ->
                        async {
                            gate.withPermit {
                                val bps = measureSpeed(url)
                                if (bps != null) {
                                    measured[id] = bps
                                    onMeasured(id, bps)
                                }
                            }
                        }
                    }.awaitAll()
            }
        }
        return measured.toMap()
    }

    private suspend fun measureSpeed(url: String): Long? =
        try {
            val mark = TimeSource.Monotonic.markNow()
            var total = 0L
            client
                .prepareGet(url) {
                    header(HttpHeaders.Range, "bytes=0-${SPEED_PROBE_BYTES - 1}")
                    timeout {
                        requestTimeoutMillis = SPEED_TIMEOUT_MS
                        connectTimeoutMillis = SPEED_TIMEOUT_MS
                        socketTimeoutMillis = SPEED_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (!response.status.isSuccess()) return@execute
                    val channel = response.bodyAsChannel()
                    val buffer = ByteArray(64 * 1024)
                    while (total < SPEED_PROBE_BYTES) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read <= 0) break
                        total += read
                    }
                }
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            if (total >= MIN_SPEED_PROBE_BYTES && elapsedMs > 0) {
                total * 1000L / elapsedMs
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private suspend fun bestOfTwo(url: String): Int? {
        val cold = measure(url, COLD_TIMEOUT_MS) ?: return null
        val warm = measure(url, WARM_TIMEOUT_MS) ?: return cold
        return minOf(cold, warm)
    }

    private suspend fun measure(
        url: String,
        timeoutMs: Long,
    ): Int? =
        try {
            val mark = TimeSource.Monotonic.markNow()
            val response =
                client.get(url) {
                    timeout {
                        requestTimeoutMillis = timeoutMs
                        connectTimeoutMillis = timeoutMs
                        socketTimeoutMillis = timeoutMs
                    }
                }
            response.bodyAsText()
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            if (response.status.isSuccess()) elapsedMs.toInt() else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private companion object {
        const val MAX_PARALLEL_PROBES = 6
        const val COLD_TIMEOUT_MS = 12_000L
        const val WARM_TIMEOUT_MS = 5_000L
        const val MAX_PARALLEL_SPEED_PROBES = 3
        const val SPEED_TIMEOUT_MS = 5_000L
        const val SPEED_TOTAL_TIMEOUT_MS = 12_000L
        const val SPEED_PROBE_BYTES = 1024L * 1024
        const val MIN_SPEED_PROBE_BYTES = 128L * 1024
        const val SPEED_PROBE_URL =
            "https://github.com/cli/cli/releases/download/v2.62.0/gh_2.62.0_linux_amd64.tar.gz"
    }
}

internal fun probeTargets(mirrors: List<MirrorConfig>): List<Pair<String, String>> =
    mirrors.mapNotNull { mirror ->
        MirrorRewriter.mirrorProbeUrl(mirror.urlTemplate)?.let { mirror.id to it }
    }
