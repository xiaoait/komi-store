package zed.rainxch.core.data.services.external

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.VisiblePackageEstimate

class AndroidExternalAppScanner(
    context: Context,
    private val manifestHintExtractor: ManifestHintExtractor,
    private val installerSourceClassifier: InstallerSourceClassifier,
) : ExternalAppScanner {
    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    private val selfPackageName: String = appContext.packageName

    // Incremental scan cache: unchanged packages (same versionCode,
    // installer and last update time) reuse the previous candidate and
    // skip label loading and fingerprint computation, so repeat scans
    // with the store switch on stay cheap. Process lifetime only.
    private data class CachedCandidate(
        val versionCode: Long,
        val lastUpdateTime: Long,
        val candidate: ExternalAppCandidate,
    )

    private val candidateCache = mutableMapOf<String, CachedCandidate>()

    override suspend fun isPermissionGranted(): Boolean =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext true
            val pkgs = listInstalledPackages(includeMeta = false)

            pkgs.size >= GRANT_THRESHOLD
        }

    override suspend fun visiblePackageCountEstimate(): VisiblePackageEstimate =
        withContext(Dispatchers.IO) {
            val granted = isPermissionGranted()
            val visible = listInstalledPackages(includeMeta = false).size
            val invisible =
                if (granted) {
                    0
                } else {
                    INVISIBLE_GUESS
                }
            VisiblePackageEstimate(
                visibleCount = visible,
                invisibleEstimate = invisible,
                permissionGranted = granted,
            )
        }

    override suspend fun snapshot(): List<ExternalAppCandidate> = snapshot(includeStoreApps = false, onProgress = { _, _ -> })

    override suspend fun snapshot(
        includeStoreApps: Boolean,
        onProgress: (checked: Int, total: Int) -> Unit,
    ): List<ExternalAppCandidate> =
        withContext(Dispatchers.IO) {
            val now = nowMillis()
            val packages =
                listInstalledPackages(includeMeta = true)
                    .filter { it.packageName != selfPackageName }
            val total = packages.size
            onProgress(0, total)
            val candidates = mutableListOf<ExternalAppCandidate>()
            packages.chunked(PROGRESS_CHUNK_SIZE).forEachIndexed { chunkIndex, chunk ->
                chunk.forEach { pkgInfo ->
                    val candidate = toCandidateCached(pkgInfo, now) ?: return@forEach
                    if (candidate.installerKind == InstallerKind.SYSTEM) return@forEach
                    if (!includeStoreApps && candidate.installerKind in STORE_INSTALLERS) {
                        return@forEach
                    }
                    candidates += candidate
                }
                val checked = ((chunkIndex + 1) * PROGRESS_CHUNK_SIZE).coerceAtMost(total)
                onProgress(checked, total)
                // Background friendly: let other work interleave between
                // chunks instead of holding the IO thread for the full list.
                yield()
            }
            candidates
        }

    override suspend fun snapshotSingle(packageName: String): ExternalAppCandidate? =
        withContext(Dispatchers.IO) {
            val info = loadSinglePackage(packageName) ?: return@withContext null
            toCandidate(info, nowMillis())
        }

    private fun listInstalledPackages(includeMeta: Boolean): List<PackageInfo> {
        val baseFlags =
            if (includeMeta) PackageManager.GET_META_DATA.toLong() else 0L

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(baseFlags))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstalledPackages(baseFlags.toInt())
            }
        }.getOrDefault(emptyList())
    }

    private fun loadSinglePackage(packageName: String): PackageInfo? =
        runCatching {
            val flags = PackageManager.GET_META_DATA.toLong()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, flags.toInt())
            }
        }.getOrNull()

    private fun toCandidateCached(
        pkgInfo: PackageInfo,
        firstSeenAt: Long,
    ): ExternalAppCandidate? {
        val cached = candidateCache[pkgInfo.packageName]
        if (cached != null &&
            cached.versionCode == longVersionCode(pkgInfo) &&
            cached.lastUpdateTime == pkgInfo.lastUpdateTime
        ) {
            return cached.candidate
        }
        val candidate = toCandidate(pkgInfo, firstSeenAt) ?: return null
        candidateCache[pkgInfo.packageName] =
            CachedCandidate(candidate.versionCode, pkgInfo.lastUpdateTime, candidate)
        return candidate
    }

    private fun toCandidate(
        pkgInfo: PackageInfo,
        firstSeenAt: Long,
    ): ExternalAppCandidate? {
        val appInfo = pkgInfo.applicationInfo ?: return null
        val packageName = pkgInfo.packageName
        val label =
            runCatching { appInfo.loadLabel(packageManager).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: packageName

        val installerKind = installerSourceClassifier.classify(packageName, appInfo)
        val manifestHint = manifestHintExtractor.extract(appInfo.metaData)
        val versionCode = longVersionCode(pkgInfo)
        val fingerprint = SigningFingerprintComputer.compute(packageManager, packageName)

        return ExternalAppCandidate(
            packageName = packageName,
            appLabel = label,
            versionName = pkgInfo.versionName,
            versionCode = versionCode,
            signingFingerprint = fingerprint,
            installerKind = installerKind,
            manifestHint = manifestHint,
            firstSeenAt = firstSeenAt,
        )
    }

    private fun longVersionCode(pkgInfo: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }

    private fun nowMillis(): Long = System.currentTimeMillis()

    companion object {
        private const val GRANT_THRESHOLD = 30
        private const val INVISIBLE_GUESS = 100
        private const val PROGRESS_CHUNK_SIZE = 25

        private val STORE_INSTALLERS =
            setOf(
                InstallerKind.STORE_PLAY,
                InstallerKind.STORE_AURORA,
                InstallerKind.STORE_GALAXY,
                InstallerKind.STORE_OEM_OTHER,
            )
    }
}
