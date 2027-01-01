package zed.rainxch.core.data.download

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.DownloadSpeedTracker
import zed.rainxch.core.domain.model.mirror.LineHealthDetector
import zed.rainxch.core.domain.model.mirror.MirrorSpeedRecord
import zed.rainxch.core.domain.model.mirror.NetworkKind
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.mirror.isFresh
import zed.rainxch.core.domain.model.mirror.isVpn
import zed.rainxch.core.domain.model.mirror.orderAutoLineIds
import zed.rainxch.core.domain.model.mirror.rankMirrorsBySpeed
import zed.rainxch.core.domain.model.mirror.shouldPreMeasure
import zed.rainxch.core.domain.model.mirror.shouldRecordActualSpeed
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.network.NetworkKindProvider
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.system.MultiSourceDownloader
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class MultiSourceDownloaderImpl(
    private val downloader: Downloader,
    private val mirrorRepository: MirrorRepository? = null,
    private val networkKindProvider: NetworkKindProvider? = null,
) : MultiSourceDownloader {
    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> =
        channelFlow {
            val tracker = DownloadSpeedTracker()

            var currentLineName: String? = null

            suspend fun emitTracked(progress: DownloadProgress) {
                val now = Clock.System.now().toEpochMilliseconds()
                val (speed, eta) = tracker.onProgress(progress.bytesDownloaded, progress.totalBytes, now)
                send(
                    progress.copy(
                        speedBytesPerSecond = speed,
                        etaSeconds = eta,
                        lineName = currentLineName,
                    ),
                )
            }

            val repo = mirrorRepository
            val autoEnabled =
                repo != null &&
                    runCatching { repo.observeAutoMode().first() }.getOrDefault(false)
            val auto = autoEnabled && MirrorRewriter.shouldRewrite(githubUrl)

            // Download: GitLab has no public prefix mirror like GitHub, so its
            // acceleration is segmented download in the platform downloader plus
            // stall detection with resume retries here. No fake mirror rewrite.
            if (autoEnabled && !auto && githubUrl.contains("gitlab", ignoreCase = true)) {
                var lastFailure: Throwable? = null
                repeat(GITLAB_ATTEMPTS) { attempt ->
                    try {
                        collectWithStallWatchdog(
                            flow = downloader.download(githubUrl, suggestedFileName, identity = identity),
                            canSwitch = attempt < GITLAB_ATTEMPTS - 1,
                            totalBytes = identity?.size?.takeIf { it > 0L },
                            onProgress = { emitTracked(it) },
                        )
                        return@channelFlow
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        lastFailure = t
                        Logger.w(t) {
                            "Download: GitLab line stalled or failed (${attempt + 1}/$GITLAB_ATTEMPTS), resuming."
                        }
                    }
                }
                throw lastFailure ?: IllegalStateException("Download: GitLab download failed")
            }

            if (!auto) {
                // Manual mode keeps the original route exactly: chosen mirror, then direct.
                val active = ProxyManager.currentMirror()
                val mirrorUrl =
                    active
                        ?.takeIf { TrafficKind.RELEASE_ASSET in it.trafficKinds }
                        ?.let { MirrorRewriter.applyTemplate(it.template, githubUrl) }
                currentLineName = if (mirrorUrl == null) "Direct GitHub" else active.name
                if (mirrorUrl == null) {
                    downloader
                        .download(githubUrl, suggestedFileName, identity = identity)
                        .collect { emitTracked(it) }
                } else {
                    try {
                        downloader
                            .download(mirrorUrl, suggestedFileName, identity = identity)
                            .collect { emitTracked(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Logger.w(t) { "Mirror: manual mirror failed, falling back to direct." }
                        currentLineName = "Direct GitHub"
                        downloader
                            .download(
                                githubUrl,
                                suggestedFileName,
                                bypassMirror = true,
                                identity = identity,
                            ).collect { emitTracked(it) }
                    }
                }
                return@channelFlow
            }

            val mirrorRepo = checkNotNull(repo)
            val network = networkKindProvider?.current() ?: NetworkKind.OTHER
            var catalog = runCatching { mirrorRepo.observeCatalog().first() }.getOrDefault(emptyList())
            var records = runCatching { mirrorRepo.observeSpeedRecords().first() }.getOrDefault(emptyList())
            val nowMs = Clock.System.now().toEpochMilliseconds()
            val bestFreshBps =
                records
                    .filter { it.network == network && it.isFresh(nowMs) }
                    .maxOfOrNull { it.bytesPerSecond } ?: 0L
            // Mirror: fresh records written by stalled lines are all near
            // zero; treating them as usable skipped re-measuring forever.
            val hasFresh = bestFreshBps >= AUTO_MEASURE_SLOW_FLOOR_BPS
            val assetSize = identity?.size ?: -1L
            val raceMode =
                runCatching { mirrorRepo.observeRaceMode().first() }.getOrDefault(true)
            if (shouldPreMeasure(assetSize, raceMode, hasFresh, network)) {
                Logger.i {
                    "Mirror: no usable speed records on $network (bestFresh=$bestFreshBps B/s), " +
                        "measuring before download."
                }
                withTimeoutOrNull(AUTO_MEASURE_TIMEOUT_MS) { mirrorRepo.measureSpeeds(network) }
                records = runCatching { mirrorRepo.observeSpeedRecords().first() }.getOrDefault(records)
                catalog = runCatching { mirrorRepo.observeCatalog().first() }.getOrDefault(catalog)
            }

            val ranked = rankMirrorsBySpeed(catalog, records, network, Clock.System.now().toEpochMilliseconds())
            val mirrorCandidates =
                ranked.mapNotNull { mirror ->
                    mirror.urlTemplate
                        ?.let { MirrorRewriter.applyTemplate(it, githubUrl) }
                        ?.let { url -> Triple(mirror.id, mirror.name, url) }
                }
            // Download: candidate order depends on the real network path.
            // VPN puts direct GitHub first (the proxy reaches it, mirrors
            // only add throttling); blacklisted direct keeps mirrors first.
            val orderedIds =
                orderAutoLineIds(
                    mirrorCandidates.map { it.first },
                    records,
                    network,
                    Clock.System.now().toEpochMilliseconds(),
                )
            val byId = mirrorCandidates.associateBy { it.first }
            val candidates =
                orderedIds.map { id ->
                    if (id == "direct") Triple("direct", "Direct GitHub", githubUrl) else byId.getValue(id)
                }
            Logger.i {
                "Mirror: auto chain on $network assetHost=${MirrorRewriter.hostOf(githubUrl)}: " +
                    candidates.joinToString { it.first }
            }

            // Download: exhausting every line once and throwing drops the
            // orchestrator into the direct authenticated API route, the
            // slowest line of all on a direct network. Loop instead: later
            // rounds keep only lines that actually moved bytes and give them
            // a longer grace period to ramp up before judging them slow.
            var lastFailure: Throwable? = null
            var roundCandidates = candidates
            for (round in 0 until AUTO_ROUNDS) {
                val movedByLine = mutableMapOf<String, Long>()
                for ((index, candidate) in roundCandidates.withIndex()) {
                    val (mirrorId, mirrorName, url) = candidate
                    // Multi-mirror segments: the ranked lines from this
                    // candidate onward each take a segment, so the usual
                    // segment count spreads across mirrors instead of
                    // stacking on one. Manual mode never reaches here.
                    // Download: the direct line segments on itself only.
                    // Spreading its segments over mirrors on a VPN drags
                    // the fast proxy route back down to mirror speed.
                    val segmentUrls =
                        if (mirrorId == "direct") {
                            listOf(url)
                        } else {
                            roundCandidates
                                .drop(index)
                                .filter { it.first != "direct" }
                                .take(MAX_SEGMENT_LINES)
                                .map { it.third }
                        }
                    currentLineName =
                        when {
                            mirrorId == "direct" && network.isVpn -> "$mirrorName · proxy"
                            segmentUrls.size > 1 -> "${segmentUrls.size} lines · $mirrorName"
                            else -> mirrorName
                        }
                    val startedAt = Clock.System.now().toEpochMilliseconds()
                    var firstBytes = -1L
                    var lastBytes = 0L
                    try {
                        collectWithStallWatchdog(
                            canSwitch = index < roundCandidates.lastIndex || round < AUTO_ROUNDS - 1,
                            slowGraceMs = if (round == 0) 25_000L else 30_000L,
                            slowFloorBps = if (round == 0) 50L * 1024 else 20L * 1024,
                            totalBytes = identity?.size?.takeIf { it > 0L },
                            flow =
                                downloader.download(
                                    url,
                                    suggestedFileName,
                                    bypassMirror = mirrorId == "direct",
                                    identity = identity,
                                    segmentUrls = segmentUrls,
                                ),
                            onProgress = { progress ->
                                if (firstBytes < 0L) firstBytes = progress.bytesDownloaded
                                lastBytes = progress.bytesDownloaded
                                emitTracked(progress)
                            },
                        )
                        recordActualSpeed(mirrorRepo, mirrorId, network, firstBytes, lastBytes, startedAt)
                        return@channelFlow
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        lastFailure = t
                        if (firstBytes >= 0L && lastBytes > firstBytes) {
                            movedByLine[mirrorId] = lastBytes - firstBytes
                        }
                        recordActualSpeed(mirrorRepo, mirrorId, network, firstBytes, lastBytes, startedAt)
                        Logger.w(t) {
                            "Download: line $mirrorId host=${MirrorRewriter.hostOf(url)} " +
                                "failed or stalled round=${round + 1} " +
                                "(${index + 1}/${roundCandidates.size}), partial kept for resume."
                        }
                    }
                }
                val survivors =
                    roundCandidates
                        .filter { (movedByLine[it.first] ?: 0L) > 0L }
                        .sortedByDescending { movedByLine[it.first] ?: 0L }
                        .take(AUTO_SURVIVORS)
                if (survivors.isNotEmpty()) roundCandidates = survivors
                Logger.i {
                    "Mirror: round ${round + 1} done, next lines: " +
                        roundCandidates.joinToString { it.first }
                }
            }
            throw lastFailure ?: IllegalStateException("Download: no mirror line available")
        }.flowOn(Dispatchers.IO)

    private suspend fun recordActualSpeed(
        repo: MirrorRepository,
        mirrorId: String,
        network: NetworkKind,
        firstBytes: Long,
        lastBytes: Long,
        startedAtMs: Long,
    ) {
        val elapsed = Clock.System.now().toEpochMilliseconds() - startedAtMs
        val moved = if (firstBytes >= 0L) lastBytes - firstBytes else 0L
        // Mirror: record slow lines too, or a dead-slow mirror keeps its
        // old good ranking and gets picked first again next time.
        if (shouldRecordActualSpeed(firstBytes, lastBytes, elapsed)) {
            runCatching {
                repo.recordSpeed(
                    MirrorSpeedRecord(
                        mirrorId = mirrorId,
                        network = network,
                        bytesPerSecond = maxOf(1L, moved * 1000L / elapsed),
                        measuredAtMs = Clock.System.now().toEpochMilliseconds(),
                    ),
                )
            }
        }
    }

    private suspend fun collectWithStallWatchdog(
        flow: Flow<DownloadProgress>,
        canSwitch: Boolean,
        totalBytes: Long?,
        slowGraceMs: Long = 8_000L,
        slowFloorBps: Long = 50L * 1024,
        onProgress: suspend (DownloadProgress) -> Unit,
    ) {
        coroutineScope {
            val progressChannel = Channel<DownloadProgress>(Channel.UNLIMITED)
            val collector =
                async {
                    try {
                        flow.collect { progressChannel.send(it) }
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        t
                    } finally {
                        progressChannel.close()
                    }
                }
            val detector =
                LineHealthDetector(
                    startedAtMs = Clock.System.now().toEpochMilliseconds(),
                    canSwitch = canSwitch,
                    slowGraceMs = slowGraceMs,
                    slowFloorBytesPerSecond = slowFloorBps,
                    totalBytes = totalBytes,
                )
            var lastSeenBytes = 0L
            var lastProgress: DownloadProgress? = null
            var stalled = false
            while (true) {
                val progress =
                    withTimeoutOrNull(STALL_POLL_MS) {
                        progressChannel.receiveCatching().getOrNull()
                    }
                if (progress == null) {
                    if (collector.isCompleted) break
                    val now = Clock.System.now().toEpochMilliseconds()
                    if (detector.onProgress(lastSeenBytes, now)) {
                        stalled = true
                        break
                    }
                    // Download: heartbeat so speed/ETA decay on screen instead
                    // of freezing at the last value while a line hangs.
                    lastProgress?.let { onProgress(it) }
                    continue
                }
                lastSeenBytes = progress.bytesDownloaded
                lastProgress = progress
                val now = Clock.System.now().toEpochMilliseconds()
                if (detector.onProgress(progress.bytesDownloaded, now)) {
                    stalled = true
                    break
                }
                onProgress(progress)
            }
            if (stalled) {
                collector.cancel()
                throw MirrorStalledException()
            }
            val failure = collector.await()
            if (failure != null) throw failure
        }
    }

    private class MirrorStalledException : Exception("Download: line stalled or too slow, switching mirror line")

    private companion object {
        const val AUTO_MEASURE_TIMEOUT_MS = 8_000L
        const val STALL_POLL_MS = 1_000L
        const val GITLAB_ATTEMPTS = 3
        const val AUTO_ROUNDS = 3
        const val AUTO_SURVIVORS = 3
        const val AUTO_MEASURE_SLOW_FLOOR_BPS = 50L * 1024
        const val MAX_SEGMENT_LINES = 4
    }
}
