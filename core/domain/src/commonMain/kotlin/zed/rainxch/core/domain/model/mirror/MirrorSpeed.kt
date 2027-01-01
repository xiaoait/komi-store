package zed.rainxch.core.domain.model.mirror

// Mirror: VPN variants keep proxy-measured speeds apart from direct ones.
// A phone-wide VPN with this app blacklisted reports plain WIFI/MOBILE,
// which is exactly the direct environment the records must describe.
enum class NetworkKind { WIFI, MOBILE, OTHER, WIFI_VPN, MOBILE_VPN, OTHER_VPN }

val NetworkKind.isVpn: Boolean
    get() = this == NetworkKind.WIFI_VPN || this == NetworkKind.MOBILE_VPN || this == NetworkKind.OTHER_VPN

// Download: on a VPN the proxy already reaches GitHub directly, so public
// mirrors only add their own throttling on top. Direct goes first there and
// mirrors stay as fallback, unless fresh records for this exact network
// prove direct is dead slow and a mirror is clearly faster. Off VPN
// (including blacklisted direct) mirrors keep leading and direct is last.
fun orderAutoLineIds(
    rankedMirrorIds: List<String>,
    records: List<MirrorSpeedRecord>,
    network: NetworkKind,
    nowMs: Long,
): List<String> {
    if (!network.isVpn) return rankedMirrorIds + "direct"
    val fresh =
        records
            .filter { it.network == network && it.isFresh(nowMs) }
            .associate { it.mirrorId to it.bytesPerSecond }
    val directBps = fresh["direct"]
    val bestMirrorBps = rankedMirrorIds.maxOfOrNull { fresh[it] ?: 0L } ?: 0L
    val directProvenSlow =
        directBps != null && directBps < VPN_DIRECT_SLOW_BPS && bestMirrorBps > directBps * 2
    return if (directProvenSlow) rankedMirrorIds + "direct" else listOf("direct") + rankedMirrorIds
}

// Download: pre-download probing only earns its delay when no fresh usable
// record exists for this network. Racing every large download re-probed all
// mirrors for up to eight seconds before the first byte, and on a VPN the
// direct line goes first anyway, so mirror probing there is pure delay.
fun shouldPreMeasure(
    assetSizeBytes: Long,
    raceMode: Boolean,
    hasFreshUsable: Boolean,
    network: NetworkKind,
): Boolean = assetSizeBytes >= PRE_MEASURE_MIN_ASSET_BYTES && raceMode && !hasFreshUsable && !network.isVpn

// Download: a resumed tail must not overwrite the line record. Resuming
// with only a little left moves few bytes over the cold-start seconds, so
// the computed rate looks dead slow and the next resume demotes a line
// that was fine. Zero movement still records, that line really is dead.
fun shouldRecordActualSpeed(
    firstBytes: Long,
    lastBytes: Long,
    elapsedMs: Long,
): Boolean {
    if (elapsedMs < 3_000L || firstBytes < 0L) return false
    val moved = lastBytes - firstBytes
    if (moved < 0L) return false
    return firstBytes == 0L || moved == 0L || moved >= RESUME_RECORD_MIN_MOVED_BYTES
}

private const val RESUME_RECORD_MIN_MOVED_BYTES = 2L * 1024 * 1024
private const val VPN_DIRECT_SLOW_BPS = 100L * 1024
private const val PRE_MEASURE_MIN_ASSET_BYTES = 20L * 1024 * 1024

data class MirrorSpeedRecord(
    val mirrorId: String,
    val network: NetworkKind,
    val bytesPerSecond: Long,
    val measuredAtMs: Long,
)

const val MIRROR_SPEED_TTL_MS: Long = 24L * 60 * 60 * 1000

fun MirrorSpeedRecord.isFresh(nowMs: Long): Boolean = bytesPerSecond > 0 && nowMs - measuredAtMs in 0..MIRROR_SPEED_TTL_MS

fun rankMirrorsBySpeed(
    mirrors: List<MirrorConfig>,
    records: List<MirrorSpeedRecord>,
    network: NetworkKind,
    nowMs: Long,
): List<MirrorConfig> {
    val fresh =
        records
            .filter { it.network == network && it.isFresh(nowMs) }
            .associate { it.mirrorId to it.bytesPerSecond }
    val stale =
        records
            .filter { it.network == network && !it.isFresh(nowMs) }
            .associate { it.mirrorId to it.bytesPerSecond }
    return mirrors
        .filter { TrafficKind.RELEASE_ASSET in it.trafficKinds && it.id != "direct" && it.autoEligible }
        .sortedWith(
            compareByDescending<MirrorConfig> { fresh[it.id] ?: -1L }
                .thenByDescending { stale[it.id] ?: -1L }
                .thenBy { if (it.status == MirrorStatus.DOWN) 1 else 0 },
        )
}

// Download: one line health judge replaces the old no-progress-only stall
// detector. A line that moves at 10KB/s never tripped the old 64KB-in-8s
// rule, so the chain sat on a dead-slow mirror forever. This judge fires on
// no first byte, no increase, or sustained speed under the floor, but only
// when the caller has another line to switch to.
class LineHealthDetector(
    private val startedAtMs: Long,
    private val canSwitch: Boolean,
    private val totalBytes: Long? = null,
    private val firstByteTimeoutMs: Long = 10_000L,
    private val noProgressMs: Long = 6_000L,
    private val slowWindowMs: Long = 6_000L,
    private val slowFloorBytesPerSecond: Long = 50L * 1024,
    private val slowGraceMs: Long = 8_000L,
    private val minDwellMs: Long = 25_000L,
) {
    private var lastBytes: Long = -1L
    private var initialBytes: Long = -1L
    private var lastIncreaseAtMs: Long = startedAtMs
    private val samples = mutableListOf<Pair<Long, Long>>()

    fun onProgress(
        bytes: Long,
        nowMs: Long,
    ): Boolean {
        if (lastBytes < 0L) {
            lastBytes = bytes
            initialBytes = bytes
            if (bytes > 0L) lastIncreaseAtMs = nowMs
        } else if (bytes > lastBytes) {
            lastBytes = bytes
            lastIncreaseAtMs = nowMs
        }
        samples += nowMs to bytes
        while (samples.size > 2 && samples[1].first <= nowMs - slowWindowMs) {
            samples.removeAt(0)
        }
        if (!canSwitch) return false
        if (lastBytes <= 0L) return nowMs - startedAtMs >= firstByteTimeoutMs
        // Download: a line that moved bytes gets a full ramp-up dwell before
        // slow or no-progress judging. Switching every few seconds repeats
        // handshake plus mirror upstream fetch and speed never climbs.
        // Zero movement since line start is exempt and judged at once.
        if (bytes > initialBytes && nowMs - startedAtMs < minDwellMs) return false
        // Download: on resume the first progress is the retained bytes, so
        // no-progress used to fire six seconds after resume while the cold
        // connections were still handshaking through the proxy, switching
        // a healthy direct line to a slow mirror. The first new byte gets
        // the same window as a fresh download first byte.
        if (bytes <= initialBytes && initialBytes > 0L &&
            nowMs - startedAtMs < firstByteTimeoutMs
        ) {
            return false
        }
        if (nowMs - lastIncreaseAtMs >= noProgressMs) return true
        val remaining = totalBytes?.let { it - bytes }
        if (remaining != null && remaining in 1..MIN_REMAINING_TO_SWITCH) return false
        if (nowMs - startedAtMs < slowGraceMs) return false
        val windowStart = samples.firstOrNull { it.first <= nowMs - slowWindowMs } ?: return false
        val windowMs = nowMs - windowStart.first
        if (windowMs < slowWindowMs) return false
        val moved = bytes - windowStart.second
        return moved * 1000L / windowMs < slowFloorBytesPerSecond
    }

    private companion object {
        const val MIN_REMAINING_TO_SWITCH = 2L * 1024 * 1024
    }
}

class DownloadSpeedTracker {
    private val samples = mutableListOf<Pair<Long, Long>>()

    fun onProgress(
        bytes: Long,
        totalBytes: Long?,
        nowMs: Long,
    ): Pair<Long, Long?> {
        if (samples.isNotEmpty() && bytes < samples.last().second) samples.clear()
        samples += nowMs to bytes
        while (samples.size > 2 && samples[1].first <= nowMs - WINDOW_MS) {
            samples.removeAt(0)
        }
        val first = samples.first()
        val elapsedMs = nowMs - first.first
        val speed =
            if (elapsedMs >= MIN_WINDOW_MS && bytes > first.second) {
                (bytes - first.second) * 1000L / elapsedMs
            } else {
                0L
            }
        val eta =
            if (speed >= MIN_ETA_SPEED && totalBytes != null && totalBytes > bytes) {
                ((totalBytes - bytes) / speed).takeIf { it <= MAX_ETA_SECONDS }
            } else {
                null
            }
        return speed to eta
    }

    private companion object {
        const val WINDOW_MS = 4_000L
        const val MIN_WINDOW_MS = 500L
        const val MIN_ETA_SPEED = 1024L
        const val MAX_ETA_SECONDS = 6L * 60 * 60
    }
}

fun formatEtaSeconds(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m ${secs}s"
        else -> "${secs}s"
    }
}

data class DownloadSegment(
    val start: Long,
    val endInclusive: Long,
) {
    val length: Long get() = endInclusive - start + 1
}

fun planSegments(
    totalBytes: Long,
    parts: Int = 4,
    minSegmentBytes: Long = 4L * 1024 * 1024,
): List<DownloadSegment> {
    if (totalBytes <= 0 || parts <= 1 || totalBytes < minSegmentBytes * 2) return emptyList()
    val count = minOf(parts.toLong(), totalBytes / minSegmentBytes).toInt()
    if (count <= 1) return emptyList()
    val size = totalBytes / count
    return (0 until count).map { i ->
        val start = i * size
        val end = if (i == count - 1) totalBytes - 1 else (i + 1) * size - 1
        DownloadSegment(start, end)
    }
}

// Multi-mirror segments: segment i starts on urls[i % urls.size] so the
// default segment count spreads across different mirrors instead of
// stacking every connection on one public mirror (per-IP throttling).
// A failed segment rotates to the next urls in order, wrapping around,
// and only that segment refills; the rest keep downloading.
fun assignSegmentUrls(
    segmentCount: Int,
    urls: List<String>,
): List<String> {
    if (segmentCount <= 0 || urls.isEmpty()) return emptyList()
    return (0 until segmentCount).map { urls[it % urls.size] }
}

fun segmentUrlRotation(
    segmentIndex: Int,
    urls: List<String>,
): List<String> {
    if (urls.isEmpty()) return emptyList()
    val start = ((segmentIndex % urls.size) + urls.size) % urls.size
    return urls.drop(start) + urls.take(start)
}
