package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.ContentRange
import zed.rainxch.core.data.download.DigestMismatchException
import zed.rainxch.core.data.download.FinishedFileReuse
import zed.rainxch.core.data.download.OrphanPolicy
import zed.rainxch.core.data.download.OrphanVerdict
import zed.rainxch.core.data.download.PartialDisposal
import zed.rainxch.core.data.download.PartialIdentity
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.download.PartialOwnership
import zed.rainxch.core.data.download.PartialRetry
import zed.rainxch.core.data.download.PartialReuse
import zed.rainxch.core.data.download.ProgressThrottle
import zed.rainxch.core.data.download.RangeDecision
import zed.rainxch.core.data.download.RangeRequest
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.network.resolveAndroidSystemProxy
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.planSegments
import zed.rainxch.core.domain.model.mirror.segmentUrlRotation
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class AndroidDownloader(
    private val files: FileLocationsProvider,
    private val tokenStore: TokenStore,
    private val digestVerifier: DigestVerifier,
) : Downloader {
    private val activeDownloads = ConcurrentHashMap<String, Call>()
    private val idsByName = ConcurrentHashMap<String, MutableSet<String>>()

    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()

    private val nameLocks = ConcurrentHashMap<String, Mutex>()

    private val clientLock = Any()
    private var cachedConfig: ProxyConfig? = null
    private var cachedSystemProxy: String? = null
    private var cachedClient: OkHttpClient? = null

    // Download: the default System config used to be uncacheable, so every
    // download, line switch and pause/resume built a fresh OkHttpClient
    // with an empty connection pool and paid full proxy plus TLS handshakes
    // per segment again. Cache it keyed by the resolved system proxy, and
    // rebuild only when that resolution actually changes.
    private fun downloadClient(): OkHttpClient {
        val config = ProxyManager.currentConfig(ProxyScope.DOWNLOAD)
        if (!config.isCacheable()) return buildClient(config)
        val systemProxy =
            if (config == ProxyConfig.System) resolveAndroidSystemProxy().toString() else null
        synchronized(clientLock) {
            cachedClient
                ?.takeIf { cachedConfig == config && cachedSystemProxy == systemProxy }
                ?.let { return it }
            cachedClient?.connectionPool?.evictAll()
            return buildClient(config).also {
                cachedConfig = config
                cachedSystemProxy = systemProxy
                cachedClient = it
            }
        }
    }

    private fun ProxyConfig.isCacheable(): Boolean =
        when (this) {
            ProxyConfig.None, ProxyConfig.System, is ProxyConfig.Http -> true
            is ProxyConfig.Socks -> username == null || password == null
        }

    private fun buildClient(config: ProxyConfig): OkHttpClient {
        Authenticator.setDefault(null)

        return OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .apply {
                when (config) {
                    is ProxyConfig.None -> {
                        proxy(Proxy.NO_PROXY)
                    }

                    is ProxyConfig.System -> {
                        proxy(resolveAndroidSystemProxy())
                    }

                    is ProxyConfig.Http -> {
                        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(config.host, config.port)))
                        if (config.username != null && config.password != null) {
                            proxyAuthenticator { _, response ->
                                response.request
                                    .newBuilder()
                                    .header(
                                        "Proxy-Authorization",
                                        Credentials.basic(config.username!!, config.password!!),
                                    ).build()
                            }
                        }
                    }

                    is ProxyConfig.Socks -> {
                        proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(config.host, config.port)))
                        if (config.username != null && config.password != null) {
                            Authenticator.setDefault(
                                object : Authenticator() {
                                    override fun getPasswordAuthentication() =
                                        PasswordAuthentication(
                                            config.username,
                                            config.password!!.toCharArray(),
                                        )
                                },
                            )
                        }
                    }
                }
            }.build()
    }

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
        segmentUrls: List<String>,
    ): Flow<DownloadProgress> =
        // Download: channelFlow, not flow. Segment coroutines report progress
        // concurrently; flow{} emit from another coroutine violates the flow
        // invariant and surfaced as a raw technical error on the phone.
        // channelFlow send is safe from any coroutine and serialises delivery.
        channelFlow {
            val client = downloadClient()

            val dirPath = files.appDownloadsDir()
            val dir = File(dirPath)
            if (!dir.exists()) dir.mkdirs()

            val rawName =
                suggestedFileName?.takeIf { it.isNotBlank() }
                    ?: url
                        .substringAfterLast('/')
                        .substringBefore('?')
                        .substringBefore('#')
                        .ifBlank { "asset-${UUID.randomUUID()}.apk" }
            val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
            require(safeName.isNotBlank() && safeName != "." && safeName != "..") {
                "Invalid file name: $rawName"
            }

            val downloadId = UUID.randomUUID().toString()

            val destination = File(dir, safeName)
            val partFile = File(dir, PartialNaming.part(safeName))
            val metaFile = File(dir, PartialNaming.meta(safeName))

            Logger.d { "Starting download: $url (id=$downloadId, partial=${partFile.name})" }

            val lock = nameLocks.computeIfAbsent(safeName) { Mutex() }
            lock.withLock {
                idsByName.computeIfAbsent(safeName) { ConcurrentHashMap.newKeySet() }.add(downloadId)
                try {
                    var attemptsMade = 0
                    var restartsMade = 0
                    while (true) {
                        try {
                            downloadAttempt(
                                client = client,
                                url = url,
                                segmentUrls = segmentUrls,
                                partFile = partFile,
                                metaFile = metaFile,
                                destination = destination,
                                downloadId = downloadId,
                                identity = identity,
                                emit = { send(it) },
                            )
                            break
                        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                            throw e
                        } catch (e: PartialRestart) {
                            if (restartsMade >= MAX_RESTARTS) {
                                throw kotlinx.io.IOException(
                                    "The bytes on disk could not be resumed for $safeName",
                                )
                            }
                            restartsMade++
                            Logger.d {
                                "The partial cannot be resumed (server refused the range, or served a span we did not ask for); restarting from zero"
                            }
                        } catch (e: PartialAborted) {
                            throw e.cause ?: e
                        } catch (e: AssetSourceGoneException) {
                            throw e
                        } catch (e: DigestMismatchException) {
                            throw e
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            if (!PartialRetry.hasAttemptsLeft(attemptsMade + 1)) {
                                Logger.e(e) {
                                    "Download failed after ${PartialRetry.MAX_ATTEMPTS} attempts"
                                }
                                throw e
                            }
                            val backoff = PartialRetry.backoffMillis(attemptsMade)
                            Logger.w(e) {
                                "Download attempt ${attemptsMade + 1} failed; retrying in ${backoff}ms"
                            }
                            delay(backoff)
                            attemptsMade++
                        }
                    }
                } finally {
                    activeDownloads.remove(downloadId)
                    cancelRequested.remove(downloadId)
                    idsByName.computeIfPresent(safeName) { _, set ->
                        set.remove(downloadId)
                        if (set.isEmpty()) null else set
                    }
                }
            }
        }.flowOn(Dispatchers.IO)

    private suspend fun downloadAttempt(
        client: OkHttpClient,
        url: String,
        segmentUrls: List<String> = emptyList(),
        partFile: File,
        metaFile: File,
        destination: File,
        downloadId: String,
        identity: AssetIdentity?,
        emit: suspend (DownloadProgress) -> Unit,
    ) {
        val stored = readIdentity(metaFile)
        val reusable =
            PartialOwnership.decideReuse(
                partExists = partFile.exists(),
                partLength = if (partFile.exists()) partFile.length() else 0L,
                meta = stored,
                incoming = identity,
            ) == PartialReuse.REUSE

        if (!reusable) {
            partFile.delete()
            metaFile.delete()
            if (partFile.exists()) {
                val truncated =
                    runCatching { FileOutputStream(partFile, false).close() }
                        .isSuccess && partFile.length() == 0L
                if (!truncated) {
                    throw kotlinx.io.IOException(
                        "Cannot discard a partial that failed its ownership check: ${partFile.absolutePath}",
                    )
                }
            }
        }
        val resumeFrom = if (partFile.exists()) partFile.length() else 0L

        val expectedDigest =
            FinishedFileReuse.digestToVerify(
                destinationExists = destination.exists(),
                destinationLength = destination.length(),
                expectedDigest = identity?.digest,
                expectedSize = identity?.size ?: -1L,
            )
        if (expectedDigest != null &&
            digestVerifier.verify(destination.absolutePath, expectedDigest) == null
        ) {
            partFile.delete()
            metaFile.delete()
            val length = destination.length()
            Logger.d { "Reusing completed file: ${destination.absolutePath} ($length bytes)" }
            emit(DownloadProgress(length, length, 100))
            return
        }

        val segmentResume =
            stored?.segmentWritten?.takeIf {
                reusable && it.isNotEmpty() && partFile.length() == (identity?.size ?: -1L)
            }
        // Download: a segmented partial is a sparse file whose length equals
        // the full asset size. Its length is never downloaded bytes; real
        // progress is the sum of per-segment written bytes. Using the sparse
        // length as resume offset showed a fake 100% and sent Range past EOF.
        val realResumeBytes = segmentResume?.sum() ?: resumeFrom
        if ((resumeFrom == 0L || segmentResume != null) &&
            trySegmentedDownload(
                client,
                url,
                segmentUrls,
                partFile,
                metaFile,
                destination,
                downloadId,
                identity,
                segmentResume.orEmpty(),
                emit,
            )
        ) {
            return
        }
        if (segmentResume != null) {
            // Segmented route unavailable on this line (range probe refused):
            // fill the holes one segment at a time on the same line instead
            // of treating the sparse length as a contiguous resume offset.
            if (fillSegmentsSequentially(
                    client,
                    url,
                    segmentUrls,
                    partFile,
                    metaFile,
                    destination,
                    downloadId,
                    identity,
                    segmentResume,
                    emit,
                )
            ) {
                return
            }
            // Server ignores Range entirely: holes cannot be filled, so the
            // sparse partial is worthless. Restart honestly from zero.
            Logger.w { "Download: range unsupported, discarding sparse partial and restarting." }
            partFile.delete()
            metaFile.delete()
            throw PartialRestart()
        }
        if (realResumeBytes > 0L) {
            // Download: show retained bytes at once so pause/resume never flashes 0.
            emit(DownloadProgress(realResumeBytes, identity?.size?.takeIf { it > 0L }, null))
        }

        val request = buildRequest(url, RangeRequest.headerValue(resumeFrom))
        val call = client.newCall(request)
        activeDownloads[downloadId] = call
        if (cancelRequested.remove(downloadId)) call.cancel()
        val cancellationHandle =
            coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                if (cause is kotlin.coroutines.cancellation.CancellationException) call.cancel()
            }
        try {
            call.execute().use { response ->
                Logger.i {
                    "Download: host=${GithubAssetAuth.hostOf(url)} finalHost=${response.request.url.host} " +
                        "code=${response.code} resumeFrom=$resumeFrom segments=1"
                }
                val contentRange = ContentRange.parse(response.header("Content-Range"))
                val decision = RangeRequest.decide(response.code, resumeFrom, contentRange)
                if (decision == RangeDecision.RESTART) {
                    partFile.delete()
                    metaFile.delete()
                    throw PartialRestart()
                }
                if (decision == RangeDecision.UNEXPECTED) {
                    if (PartialDisposal.shouldDiscardPartial(response.code, explicitDiscard = false)) {
                        partFile.delete()
                        metaFile.delete()
                        throw AssetSourceGoneException(response.code)
                    }
                    throw kotlinx.io.IOException("Unexpected code ${response.code}")
                }

                val total = totalBytes(response, resumeFrom, contentRange)
                if (decision == RangeDecision.APPEND &&
                    resumeFrom > 0L &&
                    stored != null &&
                    stored.size > 0L &&
                    total != null &&
                    stored.size != total
                ) {
                    partFile.delete()
                    metaFile.delete()
                    throw PartialRestart()
                }

                writeIdentity(
                    metaFile,
                    identity?.let {
                        PartialIdentity(
                            assetId = it.assetId,
                            digest = it.digest,
                            size = if (it.size > 0L) it.size else (total ?: resumeFrom),
                        )
                    } ?: PartialIdentity(assetId = 0L, digest = null, size = total ?: resumeFrom),
                )

                val append = decision == RangeDecision.APPEND
                if (!append) partFile.delete()
                val base = if (append) resumeFrom else 0L

                response.body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(partFile, append), BUFFER_SIZE).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        val throttle = ProgressThrottle()
                        var downloaded = base
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            downloaded += bytesRead
                            val percent =
                                total?.takeIf { it > 0L }?.let {
                                    ((downloaded * 100L) / it).toInt().coerceAtMost(99)
                                }
                            val progress = DownloadProgress(downloaded, total, percent)
                            if (throttle.shouldEmit(progress)) emit(progress)
                        }
                    }
                }

                val finalLength = partFile.length()
                if (finalLength <= 0L) {
                    throw IllegalStateException(
                        "Download produced empty file: ${partFile.absolutePath}",
                    )
                }
                if (total != null && total > 0L && finalLength != total) {
                    throw kotlinx.io.IOException(
                        "Incomplete download: got $finalLength of $total bytes",
                    )
                }

                val expectedDigestValue = identity?.digest
                if (expectedDigestValue != null) {
                    val mismatch = digestVerifier.verify(partFile.absolutePath, expectedDigestValue)
                    if (mismatch != null) {
                        partFile.delete()
                        metaFile.delete()
                        throw DigestMismatchException(
                            "Download: digest mismatch from this line ($mismatch)",
                        )
                    }
                }

                moveAtomic(partFile, destination)
                metaFile.delete()

                Logger.d { "Download complete: ${destination.absolutePath}" }
                val finalPercent =
                    total?.takeIf { it > 0L }?.let { ((finalLength * 100L) / it).toInt() } ?: 100
                emit(DownloadProgress(finalLength, total, finalPercent))
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (call.isCanceled()) {
                coroutineContext.ensureActive()
                throw PartialAborted(e)
            }
            throw e
        } finally {
            cancellationHandle?.dispose()
        }
    }

    private suspend fun downloadSegmentOnce(
        client: OkHttpClient,
        segmentUrl: String,
        index: Int,
        segment: zed.rainxch.core.domain.model.mirror.DownloadSegment,
        partFile: File,
        downloadId: String,
        calls: MutableSet<Call>,
        segmentState: java.util.concurrent.atomic.AtomicLongArray,
        downloaded: AtomicLong,
        expectedSize: Long,
        lastEmitAt: AtomicLong,
        persistSegmentState: () -> Unit,
        emit: suspend (DownloadProgress) -> Unit,
    ) {
        val already = segmentState.get(index)
        if (already >= segment.length) return
        val request =
            buildRequest(
                segmentUrl,
                "bytes=${segment.start + already}-${segment.endInclusive}",
            )
        val call = client.newCall(request)
        calls.add(call)
        activeDownloads["$downloadId-seg$index"] = call
        try {
            call.execute().use { response ->
                if (response.code != 206) {
                    throw kotlinx.io.IOException(
                        "Download: segment $index code ${response.code}",
                    )
                }
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(segment.start + already)
                    val buffer = ByteArray(BUFFER_SIZE)
                    var written = already
                    response.body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            written += read
                            segmentState.set(index, written)
                            val total = downloaded.addAndGet(read.toLong())
                            val now = System.currentTimeMillis()
                            val last = lastEmitAt.get()
                            if (now - last >= 500L &&
                                lastEmitAt.compareAndSet(last, now)
                            ) {
                                persistSegmentState()
                                emit(
                                    DownloadProgress(
                                        total,
                                        expectedSize,
                                        ((total * 100L) / expectedSize)
                                            .toInt()
                                            .coerceAtMost(99),
                                    ),
                                )
                            }
                        }
                    }
                    if (written != segment.length) {
                        throw kotlinx.io.IOException(
                            "Download: segment $index got $written of ${segment.length}",
                        )
                    }
                }
            }
        } finally {
            calls.remove(call)
            activeDownloads.remove("$downloadId-seg$index")
        }
    }

    private suspend fun trySegmentedDownload(
        client: OkHttpClient,
        url: String,
        segmentUrls: List<String> = emptyList(),
        partFile: File,
        metaFile: File,
        destination: File,
        downloadId: String,
        identity: AssetIdentity?,
        resumeWritten: List<Long>,
        emit: suspend (DownloadProgress) -> Unit,
    ): Boolean {
        val expectedSize = identity?.size ?: -1L
        if (expectedSize < SEGMENTED_MIN_BYTES) return false
        val segmentCount =
            when {
                resumeWritten.isNotEmpty() -> resumeWritten.size

                ProxyManager.currentSegmentThreads() > 0 -> ProxyManager.currentSegmentThreads()

                // Download: direct origin (the VPN route) is not a public
                // mirror, so more segments do not trip per-IP mirror
                // throttling; a single proxied connection is often the
                // bottleneck. Manual thread setting still wins above, and
                // a resumed partial keeps its original segment count.
                GithubAssetAuth.isGithubHost(url) || url.contains("gitlab", ignoreCase = true) -> 8

                else -> 2
            }
        if (segmentCount <= 1 && resumeWritten.isEmpty()) return false
        val segments = planSegments(expectedSize, parts = segmentCount)
        if (segments.isEmpty()) return false

        // Download: a segmented partial already proved this line serves
        // ranges, so resume goes straight to the segments. Probing again
        // added a full redirect chain round trip through the proxy before
        // the first resumed byte, and a probe hiccup dropped the resume
        // into sequential segment filling, far slower than parallel.
        if (resumeWritten.size != segments.size) {
            val probeCall = client.newCall(buildRequest(url, "bytes=0-0"))
            val probeTotal =
                try {
                    probeCall.execute().use { response ->
                        Logger.i {
                            "Download: host=${GithubAssetAuth.hostOf(url)} finalHost=${response.request.url.host} " +
                                "code=${response.code} segments=$segmentCount probe=range"
                        }
                        if (response.code != 206) return false
                        ContentRange.parse(response.header("Content-Range"))?.total
                    }
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return false
                }
            if (probeTotal != null && probeTotal != expectedSize) return false
        }

        val resuming = resumeWritten.size == segments.size
        Logger.i {
            "Download: segmented ${segments.size} parts for ${destination.name}" +
                if (resuming) " resuming ${resumeWritten.sum()} bytes" else ""
        }
        val segmentState =
            java.util.concurrent.atomic.AtomicLongArray(segments.size).apply {
                if (resuming) {
                    segments.forEachIndexed { index, segment ->
                        set(index, resumeWritten[index].coerceIn(0L, segment.length))
                    }
                }
            }

        fun persistSegmentState() {
            writeIdentity(
                metaFile,
                PartialIdentity(
                    assetId = identity?.assetId ?: 0L,
                    digest = identity?.digest,
                    size = expectedSize,
                    segmentWritten = List(segments.size) { segmentState.get(it) },
                ),
            )
        }
        persistSegmentState()
        if (!resuming) {
            partFile.delete()
            RandomAccessFile(partFile, "rw").use { it.setLength(expectedSize) }
        }
        val downloaded = AtomicLong(List(segments.size) { segmentState.get(it) }.sum())
        emit(
            DownloadProgress(
                downloaded.get(),
                expectedSize,
                ((downloaded.get() * 100L) / expectedSize).toInt().coerceAtMost(99),
            ),
        )
        val lastEmitAt = AtomicLong(0L)
        val calls = ConcurrentHashMap.newKeySet<Call>()
        val cancellationHandle =
            coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                if (cause is kotlin.coroutines.cancellation.CancellationException) {
                    calls.forEach { it.cancel() }
                }
            }
        try {
            coroutineScope {
                segments
                    .mapIndexed { index, segment ->
                        async(Dispatchers.IO) {
                            if (segmentState.get(index) >= segment.length) return@async
                            // Multi-mirror: this segment starts on its own
                            // mirror and rotates to the next ones on
                            // failure, refilling only its own remaining
                            // bytes. Other segments keep downloading.
                            val rotation =
                                segmentUrlRotation(index, segmentUrls.ifEmpty { listOf(url) })
                            var lastSegmentFailure: Exception? = null
                            for ((rotationIndex, segmentUrl) in rotation.withIndex()) {
                                try {
                                    downloadSegmentOnce(
                                        client = client,
                                        segmentUrl = segmentUrl,
                                        index = index,
                                        segment = segment,
                                        partFile = partFile,
                                        downloadId = downloadId,
                                        calls = calls,
                                        segmentState = segmentState,
                                        downloaded = downloaded,
                                        expectedSize = expectedSize,
                                        lastEmitAt = lastEmitAt,
                                        persistSegmentState = { persistSegmentState() },
                                        emit = emit,
                                    )
                                    lastSegmentFailure = null
                                    break
                                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    lastSegmentFailure = e
                                    persistSegmentState()
                                    Logger.w(e) {
                                        "Download: segment $index line " +
                                            "${GithubAssetAuth.hostOf(segmentUrl)} failed " +
                                            "(${rotationIndex + 1}/${rotation.size}), " +
                                            "refilling this segment on the next line."
                                    }
                                }
                            }
                            lastSegmentFailure?.let { throw it }
                            persistSegmentState()
                        }
                    }.awaitAll()
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // Download: pause and line-switch cancel here. Keep the sparse
            // partial plus segment state so resume continues, never restart.
            persistSegmentState()
            Logger.i { "Download: segmented paused/switching at ${downloaded.get()} bytes, partial kept." }
            throw e
        } catch (e: Exception) {
            persistSegmentState()
            if (downloaded.get() > 0L) {
                // Progress exists. A segment error used to abort the whole
                // line at once, so the chain cycled mirrors every couple of
                // seconds and never ramped up. Fill the remaining holes one
                // segment at a time on this same line first; only a fill
                // failure hands over to the next line, partial kept.
                Logger.w(e) {
                    "Download: segmented failed at ${downloaded.get()} bytes, " +
                        "filling remaining segments sequentially on same line."
                }
                val writtenNow = List(segments.size) { segmentState.get(it) }
                if (fillSegmentsSequentially(
                        client,
                        url,
                        segmentUrls,
                        partFile,
                        metaFile,
                        destination,
                        downloadId,
                        identity,
                        writtenNow,
                        emit,
                    )
                ) {
                    return true
                }
                throw PartialAborted(e)
            }
            Logger.w(e) { "Download: segmented failed, falling back to single connection." }
            partFile.delete()
            metaFile.delete()
            return false
        } finally {
            cancellationHandle?.dispose()
        }

        if (partFile.length() != expectedSize) {
            partFile.delete()
            metaFile.delete()
            return false
        }
        val digest = identity?.digest
        if (digest != null) {
            var mismatch = digestVerifier.verify(partFile.absolutePath, digest)
            if (mismatch != null && segmentUrls.isNotEmpty()) {
                // Hash mismatch with several lines in play: one bad line
                // may have served wrong bytes for its segment. Refill
                // every segment once on rotated lines before discarding
                // the whole partial.
                Logger.w {
                    "Download: digest mismatch ($mismatch), refilling segments on rotated lines."
                }
                val zeroed = List(segments.size) { 0L }
                writeIdentity(
                    metaFile,
                    PartialIdentity(
                        assetId = identity.assetId,
                        digest = digest,
                        size = expectedSize,
                        segmentWritten = zeroed,
                    ),
                )
                val refilled =
                    fillSegmentsSequentially(
                        client,
                        url,
                        segmentUrls.drop(1) + segmentUrls.take(1),
                        partFile,
                        metaFile,
                        destination,
                        downloadId,
                        identity,
                        zeroed,
                        emit,
                    )
                mismatch =
                    if (refilled) digestVerifier.verify(partFile.absolutePath, digest) else mismatch
            }
            if (mismatch != null) {
                partFile.delete()
                metaFile.delete()
                throw DigestMismatchException("Download: digest mismatch from this line ($mismatch)")
            }
        }
        moveAtomic(partFile, destination)
        metaFile.delete()
        emit(DownloadProgress(expectedSize, expectedSize, 100))
        return true
    }

    // Download: fill incomplete segments one Range request at a time. Used
    // when parallel segments fail on a line and when resuming a sparse
    // partial on a line whose range probe refused. Returns false only when
    // the server does not honour Range at all (200 instead of 206).
    private suspend fun fillSegmentsSequentially(
        client: OkHttpClient,
        url: String,
        segmentUrls: List<String> = emptyList(),
        partFile: File,
        metaFile: File,
        destination: File,
        downloadId: String,
        identity: AssetIdentity?,
        resumeWritten: List<Long>,
        emit: suspend (DownloadProgress) -> Unit,
    ): Boolean {
        val expectedSize = identity?.size ?: -1L
        if (expectedSize <= 0L || resumeWritten.isEmpty()) return false
        val segments = planSegments(expectedSize, parts = resumeWritten.size)
        if (segments.size != resumeWritten.size) return false
        val state = resumeWritten.toMutableList()
        var downloaded = state.sum()

        fun persist() {
            writeIdentity(
                metaFile,
                PartialIdentity(
                    assetId = identity?.assetId ?: 0L,
                    digest = identity?.digest,
                    size = expectedSize,
                    segmentWritten = state.toList(),
                ),
            )
        }
        emit(
            DownloadProgress(
                downloaded,
                expectedSize,
                ((downloaded * 100L) / expectedSize).toInt().coerceAtMost(99),
            ),
        )
        for ((index, segment) in segments.withIndex()) {
            var written = state[index].coerceIn(0L, segment.length)
            if (written >= segment.length) continue
            val fillUrl =
                segmentUrlRotation(index, segmentUrls.ifEmpty { listOf(url) }).first()
            val call =
                client.newCall(
                    buildRequest(fillUrl, "bytes=${segment.start + written}-${segment.endInclusive}"),
                )
            activeDownloads["$downloadId-fill$index"] = call
            val cancellationHandle =
                coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause is kotlin.coroutines.cancellation.CancellationException) call.cancel()
                }
            try {
                call.execute().use { response ->
                    Logger.i {
                        "Download: host=${GithubAssetAuth.hostOf(fillUrl)} " +
                            "finalHost=${response.request.url.host} code=${response.code} " +
                            "fillSegment=$index"
                    }
                    if (response.code != 206) return false
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(segment.start + written)
                        val buffer = ByteArray(BUFFER_SIZE)
                        var lastEmitAt = 0L
                        response.body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                raf.write(buffer, 0, read)
                                written += read
                                downloaded += read
                                state[index] = written
                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= 500L) {
                                    lastEmitAt = now
                                    persist()
                                    emit(
                                        DownloadProgress(
                                            downloaded,
                                            expectedSize,
                                            ((downloaded * 100L) / expectedSize)
                                                .toInt()
                                                .coerceAtMost(99),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                persist()
                throw e
            } catch (e: Exception) {
                persist()
                if (call.isCanceled()) {
                    coroutineContext.ensureActive()
                    throw PartialAborted(e)
                }
                throw PartialAborted(e)
            } finally {
                cancellationHandle?.dispose()
                activeDownloads.remove("$downloadId-fill$index")
            }
            if (written != segment.length) {
                persist()
                throw PartialAborted(
                    kotlinx.io.IOException("Download: fill segment $index got $written of ${segment.length}"),
                )
            }
            persist()
        }
        if (downloaded != expectedSize || partFile.length() != expectedSize) return false
        val digest = identity?.digest
        if (digest != null) {
            val mismatch = digestVerifier.verify(partFile.absolutePath, digest)
            if (mismatch != null) {
                partFile.delete()
                metaFile.delete()
                throw DigestMismatchException("Download: digest mismatch from this line ($mismatch)")
            }
        }
        moveAtomic(partFile, destination)
        metaFile.delete()
        emit(DownloadProgress(expectedSize, expectedSize, 100))
        return true
    }

    private suspend fun buildRequest(
        url: String,
        rangeHeader: String?,
    ): Request =
        Request
            .Builder()
            .url(url)
            .apply {
                val token = githubToken()
                if (token != null && GithubAssetAuth.isGithubHost(url)) {
                    header("Authorization", "Bearer $token")
                    if (GithubAssetAuth.isGithubApiHost(url)) {
                        header("Accept", "application/octet-stream")
                    }
                }
                if (rangeHeader != null) header("Range", rangeHeader)
            }.build()

    private fun readIdentity(metaFile: File): PartialIdentity? =
        try {
            if (metaFile.exists()) PartialIdentity.parse(metaFile.readText()) else null
        } catch (e: Exception) {
            Logger.w(e) { "Unreadable sidecar ${metaFile.name}; treating the partial as unattributable" }
            null
        }

    private fun writeIdentity(
        metaFile: File,
        identity: PartialIdentity,
    ) {
        try {
            metaFile.writeText(identity.serialize())
        } catch (e: Exception) {
            Logger.w(e) { "Failed to persist sidecar ${metaFile.name}" }
        }
    }

    private fun totalBytes(
        response: Response,
        resumeFrom: Long,
        contentRange: ContentRange?,
    ): Long? {
        val declared = contentRange?.total
        if (declared != null && declared > 0L) return declared
        val contentLength = response.body.contentLength()
        if (contentLength > 0L) return if (response.code == 206) resumeFrom + contentLength else contentLength
        return null
    }

    private suspend fun githubToken(): String? =
        try {
            tokenStore
                .currentToken()
                ?.accessToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun moveAtomic(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int =
        withContext(Dispatchers.IO) {
            val dir = File(files.appDownloadsDir())
            if (!dir.exists()) return@withContext 0

            val names = dir.list()?.toList().orEmpty()
            val liveNames = claimedNames + idsByName.keys
            val legacyPartNames = names.filter { PartialNaming.isLegacyPartFile(it) }
            val metaNames = names.filter { PartialNaming.isMetaFile(it) }
            val assetNames =
                (
                    legacyPartNames.mapNotNull { PartialNaming.assetNameOfPart(it) } +
                        metaNames.mapNotNull { PartialNaming.assetNameOfMeta(it) }
                ).toSet()

            var removed = 0
            for (assetName in assetNames) {
                val part = File(dir, PartialNaming.part(assetName))
                val meta = File(dir, PartialNaming.meta(assetName))

                val verdict =
                    OrphanPolicy.classify(
                        partExists = part.exists(),
                        metaExists = meta.exists(),
                        isClaimed = assetName in liveNames,
                    )
                removed += applyVerdict(verdict, part, meta)

                if (assetName in liveNames) continue
                legacyPartNames
                    .filter { PartialNaming.assetNameOfPart(it) == assetName && it != part.name }
                    .map { File(dir, it) }
                    .forEach { if (it.delete()) removed++ }
            }
            if (removed > 0) Logger.d { "Reclaimed $removed orphaned partial file(s)" }
            removed
        }

    private fun applyVerdict(
        verdict: OrphanVerdict,
        part: File,
        meta: File,
    ): Int {
        var removed = 0
        when (verdict) {
            OrphanVerdict.KEEP -> Unit
            OrphanVerdict.DROP_PART_ONLY -> if (part.delete()) removed++
            OrphanVerdict.DROP_META_ONLY -> if (meta.delete()) removed++
        }
        return removed
    }

    override suspend fun saveToFile(
        url: String,
        suggestedFileName: String?,
    ): String =
        withContext(Dispatchers.IO) {
            val rawName =
                suggestedFileName?.takeIf { it.isNotBlank() }
                    ?: url
                        .substringAfterLast('/')
                        .substringBefore('?')
                        .substringBefore('#')
                        .ifBlank { "asset-${UUID.randomUUID()}.apk" }
            val safeName = rawName.substringAfterLast('/').substringAfterLast('\\')
            require(safeName.isNotBlank() && safeName != "." && safeName != "..") {
                "Invalid file name: $rawName"
            }

            val file = File(files.appDownloadsDir(), safeName)

            Logger.d { "saveToFile downloading file..." }
            download(url, suggestedFileName).collect { }

            file.absolutePath
        }

    override suspend fun getDownloadedFilePath(fileName: String): String? =
        withContext(Dispatchers.IO) {
            val file = File(files.appDownloadsDir(), fileName)

            if (file.exists() && file.length() > 0) {
                file.absolutePath
            } else {
                null
            }
        }

    override suspend fun cancelDownload(fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            val ids = idsByName.remove(fileName)?.toList().orEmpty()
            if (ids.isEmpty()) return@withContext false

            for (id in ids) {
                cancelRequested.add(id)
                activeDownloads.remove(id)?.takeIf { !it.isCanceled() }?.cancel()
                activeDownloads.keys
                    .filter { it.startsWith("$id-") }
                    .forEach { key ->
                        activeDownloads.remove(key)?.takeIf { !it.isCanceled() }?.cancel()
                    }
            }

            true
        }

    override suspend fun discardPartial(fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            cancelDownload(fileName)

            val dir = File(files.appDownloadsDir())
            val lock = nameLocks[fileName]
            if (lock == null) {
                deletePartialPair(dir, fileName)
            } else {
                lock.withLock { deletePartialPair(dir, fileName) }
            }
        }

    private fun deletePartialPair(
        dir: File,
        safeName: String,
    ): Boolean {
        val partRemoved = File(dir, PartialNaming.part(safeName)).delete()
        val metaRemoved = File(dir, PartialNaming.meta(safeName)).delete()
        return partRemoved || metaRemoved
    }

    private class PartialRestart : Exception()

    private class PartialAborted(
        cause: Throwable,
    ) : Exception(cause)

    private companion object {
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_RESTARTS = 2
        private const val SEGMENT_COUNT = 4
        private const val SEGMENTED_MIN_BYTES = 16L * 1024 * 1024
    }
}
