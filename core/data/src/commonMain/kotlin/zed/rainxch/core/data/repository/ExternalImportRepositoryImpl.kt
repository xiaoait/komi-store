package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.dto.ExternalMatchRequest
import zed.rainxch.core.data.dto.GithubRepoSearchResponse
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.SigningFingerprintDao
import zed.rainxch.core.data.local.db.entities.ExternalLinkEntity
import zed.rainxch.core.data.local.db.entities.SigningFingerprintEntity
import zed.rainxch.core.data.mappers.hasGitCodeOwnerRepoPath
import zed.rainxch.core.data.mappers.isGitCodeCodeRepo
import zed.rainxch.core.data.mappers.isGitCodeMirror
import zed.rainxch.core.data.mappers.toRepoMatchResults
import zed.rainxch.core.data.mappers.toRequestItem
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitCodeClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.GitLabClientRegistry
import zed.rainxch.core.data.network.GiteeClientRegistry
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchScoring
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import zed.rainxch.core.domain.system.ScanResult
import zed.rainxch.core.domain.utils.RepositoryUrlParser
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

class ExternalImportRepositoryImpl(
    private val scanner: ExternalAppScanner,
    private val externalLinkDao: ExternalLinkDao,
    private val installedAppDao: InstalledAppDao,
    private val signingFingerprintDao: SigningFingerprintDao,
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val externalMatchApi: ExternalMatchApi,
    private val backendClient: BackendApiClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val gitlabClientRegistry: GitLabClientRegistry,
    private val gitcodeClientRegistry: GitCodeClientRegistry,
    private val giteeClientRegistry: GiteeClientRegistry,
    private val githubClientProvider: GitHubClientProvider,
    private val tweaksRepository: TweaksRepository,
    private val starredRepository: StarredRepository,
) : ExternalImportRepository {
    private val githubClient: HttpClient get() = githubClientProvider.client

    private val candidateSnapshot = MutableStateFlow<Map<String, ExternalAppCandidate>>(emptyMap())

    override fun pendingCandidatesFlow(): Flow<List<ExternalAppCandidate>> =
        combine(
            candidateSnapshot,
            externalLinkDao.observePendingReview(),
        ) { snapshot, pendingRows ->
            val pendingPackages = pendingRows.map { it.packageName }.toSet()
            pendingPackages.mapNotNull { snapshot[it] }
        }

    override fun pendingCandidateCountFlow(): Flow<Int> = externalLinkDao.observePendingReviewCount()

    override suspend fun scheduleInitialScanIfNeeded() {
        migrateLegacyInitialScanFlag()
        val firstLaunch =
            runCatching {
                ksafe.safeGet<Long?>(K_INITIAL_SCAN_AT, null)
            }.getOrNull() == null
        runCatching {
            runFullScan()
        }.onSuccess {
            if (firstLaunch) markInitialScanComplete()
        }.onFailure {
            Logger.w(it) { "External scan failed; will retry on next launch." }
        }
    }

    override suspend fun runFullScan(
        includeUnverified: Boolean,
        onProgress: (checked: Int, total: Int) -> Unit,
    ): ScanResult {
        val started = nowMillis()
        val granted = scanner.isPermissionGranted()
        val includeStoreApps =
            runCatching { tweaksRepository.getIncludeStoreAppsInScanValue() }
                .getOrDefault(false)
        Logger.d { "Scan: full scan includeStoreApps=$includeStoreApps" }
        val rawCandidates = scanner.snapshot(includeStoreApps, onProgress)
        // Apps already tracked by the store are not link candidates — offering them
        // would let the user re-link an already-managed app and create a conflicting
        // entry (GH#729). prunePendingReviewNotIn below also clears any stale rows.
        val trackedPackages =
            runCatching { installedAppDao.getTrackedPackageNames().toSet() }.getOrDefault(emptySet())
        val candidates =
            (
                if (includeUnverified) {
                    rawCandidates
                } else {
                    rawCandidates.filter { hasPositiveEvidence(it) }
                }
            ).filterNot { it.packageName in trackedPackages }
        candidateSnapshot.update { candidates.associateBy { it.packageName } }

        val now = nowMillis()
        var newCandidates = 0
        var pendingReview = 0
        var preservedDecisions = 0

        candidates.forEach { candidate ->
            val existing = externalLinkDao.get(candidate.packageName)
            val updated = mergeCandidate(existing, candidate, now)
            if (existing == null) newCandidates++
            if (updated.state == ExternalLinkState.PENDING_REVIEW.name) pendingReview++
            if (existing != null && updated.state != ExternalLinkState.PENDING_REVIEW.name) preservedDecisions++
            externalLinkDao.upsert(updated)
        }

        val livePackages = candidates.map { it.packageName }.toSet()
        runCatching { externalLinkDao.prunePendingReviewNotIn(livePackages) }
            .onFailure { Logger.d { "prune pending failed: ${it.message}" } }

        val durationMs = nowMillis() - started

        return ScanResult(
            totalCandidates = candidates.size,
            newCandidates = newCandidates,
            autoLinked = 0,
            pendingReview = pendingReview,
            durationMillis = durationMs,
            permissionGranted = granted,
        )
    }

    override suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult {
        val started = nowMillis()
        val granted = scanner.isPermissionGranted()
        val now = nowMillis()
        var newCandidates = 0
        var pendingReview = 0
        val deltaCandidates = mutableListOf<ExternalAppCandidate>()
        val trackedPackages =
            runCatching { installedAppDao.getTrackedPackageNames().toSet() }.getOrDefault(emptySet())

        changedPackageNames.forEach { pkg ->
            val rawCandidate = scanner.snapshotSingle(pkg)
            val existing = externalLinkDao.get(pkg)

            if (pkg in trackedPackages) {
                if (existing != null) externalLinkDao.deleteByPackageName(pkg)
                return@forEach
            }

            if (rawCandidate == null) {
                if (existing != null) {
                    externalLinkDao.deleteByPackageName(pkg)
                }
                return@forEach
            }

            if (!hasPositiveEvidence(rawCandidate)) {
                if (existing?.state == ExternalLinkState.PENDING_REVIEW.name) {
                    externalLinkDao.deleteByPackageName(pkg)
                }
                return@forEach
            }

            deltaCandidates += rawCandidate
            val updated = mergeCandidate(existing, rawCandidate, now)
            if (existing == null) newCandidates++
            if (updated.state == ExternalLinkState.PENDING_REVIEW.name) pendingReview++
            externalLinkDao.upsert(updated)
        }

        if (deltaCandidates.isNotEmpty()) {
            candidateSnapshot.update { current ->
                current.toMutableMap().apply {
                    deltaCandidates.forEach { put(it.packageName, it) }
                }
            }
        }

        return ScanResult(
            totalCandidates = deltaCandidates.size,
            newCandidates = newCandidates,
            autoLinked = 0,
            pendingReview = pendingReview,
            durationMillis = nowMillis() - started,
            permissionGranted = granted,
        )
    }

    override suspend fun resolveMatches(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> {
        if (candidates.isEmpty()) return emptyList()
        val blacklist = readBlacklist().toSet()

        val fingerprintHits = mutableMapOf<String, RepoMatchSuggestion>()
        candidates.forEach { candidate ->
            val fp = candidate.signingFingerprint ?: return@forEach
            val hit =
                runCatching { signingFingerprintDao.lookup(fp) }
                    .onFailure { Logger.d { "signing fingerprint lookup failed: ${it.message}" } }
                    .getOrNull() ?: return@forEach
            fingerprintHits[candidate.packageName] =
                RepoMatchSuggestion(
                    owner = hit.repoOwner,
                    repo = hit.repoName,
                    confidence = FINGERPRINT_CONFIDENCE,
                    source = RepoMatchSource.FINGERPRINT,
                )
        }

        // Batches run a few at a time instead of one after another: with a
        // thousand candidates the serial loop was forty round trips deep,
        // which on a direct connection read as association hanging. A
        // failed batch retries once; a second failure leaves those
        // candidates with no backend suggestion (never a cached empty
        // result) and the search fallbacks below still cover them.
        val backendResults = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val batchSemaphore = kotlinx.coroutines.sync.Semaphore(MATCH_BATCH_CONCURRENCY)
        val batchResponses =
            kotlinx.coroutines.coroutineScope {
                candidates
                    .chunked(MATCH_BATCH_SIZE)
                    .map { batch ->
                        async {
                            batchSemaphore.withPermit {
                                val request =
                                    ExternalMatchRequest(
                                        platform = "android",
                                        candidates = batch.map { it.toRequestItem() },
                                    )
                                var result = externalMatchApi.match(request)
                                if (result.isFailure) {
                                    Logger.w(result.exceptionOrNull()) {
                                        "external-match batch failed; retrying once"
                                    }
                                    result = externalMatchApi.match(request)
                                }
                                result
                                    .onFailure { error ->
                                        Logger.w(error) { "external-match batch failed twice; continuing" }
                                    }.getOrNull()
                            }
                        }
                    }.awaitAll()
            }
        batchResponses.filterNotNull().forEach { response ->
            response.toRepoMatchResults().forEach { result ->
                backendResults
                    .getOrPut(result.packageName) { mutableListOf() }
                    .addAll(result.suggestions)
            }
        }

        val forgejoHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val forgejoHostList = forgejoSearchHosts()
        val hasUserHosts =
            runCatching {
                tweaksRepository.getCustomForgeHosts().first().isNotEmpty()
            }.getOrDefault(false)
        if (forgejoHostList.isNotEmpty()) {
            val totalBudget = if (hasUserHosts) FORGEJO_SEARCH_CANDIDATE_BUDGET * 2 else FORGEJO_SEARCH_CANDIDATE_BUDGET
            val eligible =
                candidates
                    .asSequence()
                    .filter { candidate ->
                        val existing =
                            listOfNotNull(
                                candidate.manifestHint?.confidence,
                                fingerprintHits[candidate.packageName]?.confidence,
                                backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                            ).maxOrNull() ?: 0.0
                        existing < FORGEJO_SEARCH_SKIP_THRESHOLD
                    }.mapNotNull { candidate ->
                        val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                        if (query == null) null else candidate to query
                    }.take(totalBudget)
                    .toList()

            data class SearchTask(
                val packageName: String,
                val host: String,
                val query: String,
            )
            val tasks =
                eligible.flatMap { (candidate, query) ->
                    forgejoHostList.map { host ->
                        SearchTask(candidate.packageName, host, query)
                    }
                }
            if (tasks.isNotEmpty()) {
                val sem = kotlinx.coroutines.sync.Semaphore(FORGEJO_SEARCH_CONCURRENCY)
                kotlinx.coroutines.coroutineScope {
                    val deferred =
                        tasks.map { task ->
                            async {
                                sem.withPermit {
                                    val hits =
                                        kotlinx.coroutines
                                            .withTimeoutOrNull(FORGEJO_SEARCH_PER_CALL_TIMEOUT_MS) {
                                                searchForgejoHostForSuggestions(task.host, task.query)
                                            }.orEmpty()
                                    task to hits
                                }
                            }
                        }
                    deferred.awaitAll().forEach { (task, hits) ->
                        if (hits.isNotEmpty()) {
                            forgejoHits
                                .getOrPut(task.packageName) { mutableListOf() }
                                .addAll(hits)
                        }
                    }
                }
            }
        }

        fun bestConfidence(candidate: ExternalAppCandidate): Double =
            listOfNotNull(
                candidate.manifestHint?.confidence,
                fingerprintHits[candidate.packageName]?.confidence,
                backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                forgejoHits[candidate.packageName]?.maxOfOrNull { it.confidence },
            ).maxOrNull() ?: 0.0

        val githubHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val githubEligible =
            candidates
                .asSequence()
                .filter { bestConfidence(it) < FORGEJO_SEARCH_SKIP_THRESHOLD }
                .mapNotNull { candidate ->
                    val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                    if (query == null) null else candidate to query
                }.take(GITHUB_SEARCH_CANDIDATE_BUDGET)
                .toList()
        if (githubEligible.isNotEmpty()) {
            val sem = kotlinx.coroutines.sync.Semaphore(GITHUB_SEARCH_CONCURRENCY)
            kotlinx.coroutines.coroutineScope {
                val deferred =
                    githubEligible.map { (candidate, query) ->
                        async {
                            sem.withPermit {
                                val hits =
                                    kotlinx.coroutines
                                        .withTimeoutOrNull(GITHUB_SEARCH_PER_CALL_TIMEOUT_MS) {
                                            searchGithubForSuggestions(query)
                                        }.orEmpty()
                                candidate.packageName to hits
                            }
                        }
                    }
                deferred.awaitAll().forEach { (packageName, hits) ->
                    if (hits.isNotEmpty()) {
                        githubHits.getOrPut(packageName) { mutableListOf() }.addAll(hits)
                    }
                }
            }
        }

        val gitlabHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val gitlabEligible =
            candidates
                .asSequence()
                .filter { bestConfidence(it) < FORGEJO_SEARCH_SKIP_THRESHOLD }
                .mapNotNull { candidate ->
                    val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                    if (query == null) null else candidate to query
                }.take(GITLAB_SEARCH_CANDIDATE_BUDGET)
                .toList()
        if (gitlabEligible.isNotEmpty()) {
            val sem = kotlinx.coroutines.sync.Semaphore(GITLAB_SEARCH_CONCURRENCY)
            kotlinx.coroutines.coroutineScope {
                val deferred =
                    gitlabEligible.map { (candidate, query) ->
                        async {
                            sem.withPermit {
                                val hits =
                                    kotlinx.coroutines
                                        .withTimeoutOrNull(GITLAB_SEARCH_PER_CALL_TIMEOUT_MS) {
                                            kotlinx.coroutines.coroutineScope {
                                                val searchDeferred =
                                                    async { searchGitlabForSuggestions(query) }
                                                val directDeferred =
                                                    async { lookupGitlabProjectDirect(candidate) }
                                                val searchHits = searchDeferred.await()
                                                val directHit = directDeferred.await()
                                                if (directHit == null) {
                                                    searchHits
                                                } else if (searchHits.any { hit ->
                                                        RepoMatchScoring.normalizeOwner(hit.owner) ==
                                                            RepoMatchScoring.normalizeOwner(directHit.owner) &&
                                                            RepoMatchScoring.normalizeName(hit.repo) ==
                                                            RepoMatchScoring.normalizeName(directHit.repo)
                                                    }
                                                ) {
                                                    searchHits
                                                } else {
                                                    searchHits + directHit
                                                }
                                            }
                                        }.orEmpty()
                                candidate.packageName to hits
                            }
                        }
                    }
                deferred.awaitAll().forEach { (packageName, hits) ->
                    if (hits.isNotEmpty()) {
                        gitlabHits.getOrPut(packageName) { mutableListOf() }.addAll(hits)
                    }
                }
            }
        }

        // GitCode search is anonymous and relevance ranked, unlike GitLab
        // substring listing, but mirrors flood it; mirror and model rows are
        // dropped inside searchGitcodeForSuggestions before suggestions form.
        val gitcodeHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val gitcodeEligible =
            candidates
                .asSequence()
                .filter { bestConfidence(it) < FORGEJO_SEARCH_SKIP_THRESHOLD }
                .mapNotNull { candidate ->
                    val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                    if (query == null) null else candidate to query
                }.take(GITCODE_SEARCH_CANDIDATE_BUDGET)
                .toList()
        if (gitcodeEligible.isNotEmpty()) {
            val sem = kotlinx.coroutines.sync.Semaphore(GITCODE_SEARCH_CONCURRENCY)
            kotlinx.coroutines.coroutineScope {
                val deferred =
                    gitcodeEligible.map { (candidate, query) ->
                        async {
                            sem.withPermit {
                                val hits =
                                    kotlinx.coroutines
                                        .withTimeoutOrNull(GITCODE_SEARCH_PER_CALL_TIMEOUT_MS) {
                                            kotlinx.coroutines.coroutineScope {
                                                val searchDeferred =
                                                    async { searchGitcodeForSuggestions(query) }
                                                val directDeferred =
                                                    async { lookupGitcodeProjectDirect(candidate) }
                                                val searchHits = searchDeferred.await()
                                                val directHit = directDeferred.await()
                                                if (directHit == null) {
                                                    searchHits
                                                } else if (searchHits.any { hit ->
                                                        RepoMatchScoring.normalizeOwner(hit.owner) ==
                                                            RepoMatchScoring.normalizeOwner(directHit.owner) &&
                                                            RepoMatchScoring.normalizeName(hit.repo) ==
                                                            RepoMatchScoring.normalizeName(directHit.repo)
                                                    }
                                                ) {
                                                    searchHits
                                                } else {
                                                    searchHits + directHit
                                                }
                                            }
                                        }.orEmpty()
                                candidate.packageName to hits
                            }
                        }
                    }
                deferred.awaitAll().forEach { (packageName, hits) ->
                    if (hits.isNotEmpty()) {
                        gitcodeHits.getOrPut(packageName) { mutableListOf() }.addAll(hits)
                    }
                }
            }
        }

        // Gitee search is anonymous and relevance ranked, but its releases
        // stay hidden without a token, so auto matching skips the source
        // entirely until one is stored; unverifiable suggestions would be
        // dropped by release verification anyway.
        val giteeHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val giteeEligible =
            candidates
                .asSequence()
                .filter { bestConfidence(it) < FORGEJO_SEARCH_SKIP_THRESHOLD }
                .mapNotNull { candidate ->
                    val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                    if (query == null) null else candidate to query
                }.take(GITEE_SEARCH_CANDIDATE_BUDGET)
                .toList()
        if (giteeEligible.isNotEmpty() &&
            !giteeClientRegistry.clientFor(RepositoryUrlParser.GITEE_HOST).hasToken()
        ) {
            Logger.d {
                "Gitee: auto match skipped for ${giteeEligible.size} candidates, " +
                    "no token stored and releases are hidden anonymously"
            }
        } else if (giteeEligible.isNotEmpty()) {
            val sem = kotlinx.coroutines.sync.Semaphore(GITEE_SEARCH_CONCURRENCY)
            kotlinx.coroutines.coroutineScope {
                val deferred =
                    giteeEligible.map { (candidate, query) ->
                        async {
                            sem.withPermit {
                                val hits =
                                    kotlinx.coroutines
                                        .withTimeoutOrNull(GITEE_SEARCH_PER_CALL_TIMEOUT_MS) {
                                            kotlinx.coroutines.coroutineScope {
                                                val searchDeferred =
                                                    async { searchGiteeForSuggestions(query) }
                                                val directDeferred =
                                                    async { lookupGiteeProjectDirect(candidate) }
                                                val searchHits = searchDeferred.await()
                                                val directHit = directDeferred.await()
                                                if (directHit == null) {
                                                    searchHits
                                                } else if (searchHits.any { hit ->
                                                        RepoMatchScoring.normalizeOwner(hit.owner) ==
                                                            RepoMatchScoring.normalizeOwner(directHit.owner) &&
                                                            RepoMatchScoring.normalizeName(hit.repo) ==
                                                            RepoMatchScoring.normalizeName(directHit.repo)
                                                    }
                                                ) {
                                                    searchHits
                                                } else {
                                                    searchHits + directHit
                                                }
                                            }
                                        }.orEmpty()
                                candidate.packageName to hits
                            }
                        }
                    }
                deferred.awaitAll().forEach { (packageName, hits) ->
                    if (hits.isNotEmpty()) {
                        giteeHits.getOrPut(packageName) { mutableListOf() }.addAll(hits)
                    }
                }
            }
        }

        val starredEligible =
            candidates
                .filter { bestConfidence(it) < FORGEJO_SEARCH_SKIP_THRESHOLD }
                .mapTo(mutableSetOf()) { it.packageName }
        val starred =
            if (starredEligible.isEmpty()) {
                emptyList()
            } else {
                runCatching { starredRepository.getAllStarred().first() }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Logger.d { "starred fetch for match failed: ${it.message}" }
                    }.getOrDefault(emptyList())
            }

        val rawResults =
            candidates.map { candidate ->
                val suggestions = mutableListOf<RepoMatchSuggestion>()
                candidate.manifestHint?.let { hint ->
                    suggestions +=
                        RepoMatchSuggestion(
                            owner = hint.owner,
                            repo = hint.repo,
                            confidence = hint.confidence,
                            source = RepoMatchSource.MANIFEST,
                        )
                }
                fingerprintHits[candidate.packageName]?.let { suggestions += it }
                backendResults[candidate.packageName]?.let { suggestions += it }
                forgejoHits[candidate.packageName]?.let {
                    suggestions += boostSearchSuggestions(candidate, it)
                }
                githubHits[candidate.packageName]?.let {
                    suggestions += boostSearchSuggestions(candidate, it)
                }
                gitlabHits[candidate.packageName]?.let {
                    suggestions += boostSearchSuggestions(candidate, it)
                }
                gitcodeHits[candidate.packageName]?.let {
                    suggestions += boostSearchSuggestions(candidate, it)
                }
                giteeHits[candidate.packageName]?.let {
                    suggestions += boostSearchSuggestions(candidate, it)
                }
                if (candidate.packageName in starredEligible) {
                    suggestions += starredMatches(candidate, starred)
                }
                // Sort before dedupe so the highest-confidence entry survives when the
                // same repo is surfaced by more than one source (e.g. backend + starred).
                val deduped =
                    suggestions
                        .filterNot { blacklistKey(candidate.packageName, it) in blacklist }
                        .sortedByDescending { it.confidence }
                        .distinctBy { suggestionKey(it) }

                RepoMatchResult(packageName = candidate.packageName, suggestions = deduped)
            }

        return verifyAndRescore(rawResults, candidates.associateBy { it.packageName }, fingerprintHits)
    }

    private fun hasPackageOrNameSignal(
        candidate: ExternalAppCandidate,
        suggestion: RepoMatchSuggestion,
    ): Boolean =
        RepoMatchScoring.hasNameSignal(
            appLabel = candidate.appLabel,
            packageName = candidate.packageName,
            repoOwner = suggestion.owner,
            repoName = suggestion.repo,
        )

    private fun suggestionKey(suggestion: RepoMatchSuggestion): String =
        "${suggestion.sourceHost ?: "github"}|${suggestion.owner}/${suggestion.repo}"

    // Release verification doubles as version cross validation: the same
    // fetch that proves an installable APK exists yields the latest stable
    // tag, which is scored against the installed version, and a signing
    // fingerprint already known for the repo adds its signal. Suggestions
    // are re-sorted after rescoring; the auto link threshold is untouched
    // because search confidence stays capped below it.
    private suspend fun verifyAndRescore(
        results: List<RepoMatchResult>,
        candidatesByPackage: Map<String, ExternalAppCandidate>,
        fingerprintHits: Map<String, RepoMatchSuggestion>,
    ): List<RepoMatchResult> {
        // Side effect cap: verification is the only network step here and it
        // reuses the release fetch for the version signal, so no extra
        // request is added. Only the top suggestions per candidate that
        // already carry a package or name signal (or high confidence) are
        // verified; the rest stay listed unverified instead of spending a
        // request each.
        val eligible =
            results.flatMap { result ->
                val candidate = candidatesByPackage[result.packageName]
                result.suggestions
                    .filterNot { it.source in RELEASE_VERIFY_SKIP_SOURCES }
                    .sortedByDescending { it.confidence }
                    .take(RELEASE_VERIFY_PER_CANDIDATE)
                    .filter { suggestion ->
                        suggestion.confidence >= RELEASE_VERIFY_MIN_CONFIDENCE ||
                            (candidate != null && hasPackageOrNameSignal(candidate, suggestion))
                    }
            }
        val unique = eligible.associateBy { suggestionKey(it) }.values
        Logger.d {
            "Scan: release verify ${unique.size} of " +
                "${results.sumOf { it.suggestions.size }} suggestions"
        }
        if (unique.size > RELEASE_VERIFY_BUDGET) {
            Logger.d { "release verify budget hit: ${unique.size} repos, capping at $RELEASE_VERIFY_BUDGET" }
        }
        val toVerify = unique.take(RELEASE_VERIFY_BUDGET)
        if (toVerify.isEmpty()) return results

        val sem = kotlinx.coroutines.sync.Semaphore(FORGEJO_SEARCH_CONCURRENCY)
        val verdicts =
            kotlinx.coroutines.coroutineScope {
                toVerify
                    .map { suggestion ->
                        async {
                            sem.withPermit {
                                val verdict =
                                    kotlinx.coroutines.withTimeoutOrNull(RELEASE_VERIFY_TIMEOUT_MS) {
                                        runCatching {
                                            fetchReleaseVerdict(
                                                suggestion.sourceHost,
                                                suggestion.owner,
                                                suggestion.repo,
                                            )
                                        }.getOrElse {
                                            if (it is CancellationException) {
                                                throw it
                                            } else {
                                                ReleaseVerdictHolder(installable = true, latestTag = null)
                                            }
                                        }
                                    } ?: ReleaseVerdictHolder(installable = true, latestTag = null)
                                suggestionKey(suggestion) to verdict
                            }
                        }
                    }.awaitAll()
                    .toMap()
            }

        return results.map { result ->
            val candidate = candidatesByPackage[result.packageName]
            val fingerprintHit = fingerprintHits[result.packageName]
            val rescored =
                result.suggestions
                    .filter { verdicts[suggestionKey(it)]?.installable != false }
                    .map { suggestion ->
                        if (candidate == null || suggestion.source in RELEASE_VERIFY_SKIP_SOURCES) {
                            suggestion
                        } else {
                            val latestTag = verdicts[suggestionKey(suggestion)]?.latestTag
                            val signatureMatches =
                                fingerprintHit != null &&
                                    RepoMatchScoring.normalizeOwner(fingerprintHit.owner) ==
                                    RepoMatchScoring.normalizeOwner(suggestion.owner) &&
                                    RepoMatchScoring.normalizeName(fingerprintHit.repo) ==
                                    RepoMatchScoring.normalizeName(suggestion.repo)
                            val versionScore =
                                RepoMatchScoring.versionSignal(candidate.versionName, latestTag)
                            val signatureScore = if (signatureMatches) SIGNATURE_SUGGESTION_BOOST else 0.0
                            val assetScore =
                                RepoMatchScoring
                                    .scoreSearchSuggestion(
                                        baseConfidence = 0.0,
                                        packageName = candidate.packageName,
                                        appLabel = candidate.appLabel,
                                        installedVersionName = candidate.versionName,
                                        repoOwner = suggestion.owner,
                                        repoName = suggestion.repo,
                                        assetNames =
                                            verdicts[suggestionKey(suggestion)]?.assetNames.orEmpty(),
                                    ).assetScore
                            if (versionScore == 0.0 && signatureScore == 0.0 && assetScore == 0.0) {
                                suggestion
                            } else {
                                val confidence =
                                    (suggestion.confidence + versionScore + signatureScore + assetScore)
                                        .coerceIn(0.05, SEARCH_BOOST_MAX_CONFIDENCE)
                                Logger.d {
                                    "MatchScore: ${candidate.packageName} -> " +
                                        "${suggestion.sourceHost ?: "github"}/${suggestion.owner}" +
                                        "/${suggestion.repo} installed=${candidate.versionName} " +
                                        "latestTag=$latestTag version=$versionScore " +
                                        "signature=$signatureScore asset=$assetScore final=$confidence"
                                }
                                suggestion.copy(confidence = confidence)
                            }
                        }
                    }.sortedByDescending { it.confidence }
            result.copy(suggestions = rescored)
        }
    }

    private suspend fun fetchReleaseVerdict(
        host: String?,
        owner: String,
        repo: String,
    ): ReleaseVerdictHolder {
        val releases =
            when {
                host == null -> {
                    backendClient.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }

                RepositoryUrlParser.isGitLabHost(host) -> {
                    val client = gitlabClientRegistry.clientFor(host)
                    client.getReleases("$owner/$repo", perPage = RELEASE_VERIFY_PAGE_SIZE)
                }

                RepositoryUrlParser.isGitCodeHost(host) -> {
                    val client =
                        gitcodeClientRegistry.clientFor(RepositoryUrlParser.GITCODE_HOST)
                    client.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }

                RepositoryUrlParser.isGiteeHost(host) -> {
                    val client =
                        giteeClientRegistry.clientFor(RepositoryUrlParser.GITEE_HOST)
                    client.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }

                else -> {
                    val client = forgejoClientRegistry.clientFor(host)
                    client.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }
            }
        return releases.fold(
            onSuccess = { list ->
                val stable = list.filter { it.draft != true && it.prerelease != true }
                ReleaseVerdictHolder(
                    installable =
                        stable.any { release ->
                            release.assets.any { it.name.endsWith(".apk", ignoreCase = true) }
                        },
                    latestTag = stable.firstOrNull()?.tagName,
                    assetNames = stable.flatMap { release -> release.assets.map { it.name } },
                )
            },
            onFailure = { ReleaseVerdictHolder(installable = true, latestTag = null) },
        )
    }

    private data class ReleaseVerdictHolder(
        val installable: Boolean,
        val latestTag: String?,
        val assetNames: List<String> = emptyList(),
    )

    override suspend fun linkManually(
        packageName: String,
        owner: String,
        repo: String,
        source: String,
    ): Result<Unit> {
        val now = nowMillis()
        return runCatching {
            val existing = externalLinkDao.get(packageName)
            val base =
                existing ?: ExternalLinkEntity(
                    packageName = packageName,
                    state = ExternalLinkState.MATCHED.name,
                    repoOwner = owner,
                    repoName = repo,
                    matchSource = source,
                    matchConfidence = 1.0,
                    signingFingerprint = null,
                    installerKind = null,
                    firstSeenAt = now,
                    lastReviewedAt = now,
                    skipExpiresAt = null,
                )
            externalLinkDao.upsert(
                base.copy(
                    state = ExternalLinkState.MATCHED.name,
                    repoOwner = owner,
                    repoName = repo,
                    matchSource = source,
                    matchConfidence = 1.0,
                    lastReviewedAt = now,
                ),
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    override suspend fun skipPackage(
        packageName: String,
        neverAsk: Boolean,
    ) {
        val existing = externalLinkDao.get(packageName)
        val state = if (neverAsk) ExternalLinkState.NEVER_ASK else ExternalLinkState.SKIPPED
        val now = nowMillis()
        val skipExpiresAt = if (neverAsk) null else now + SKIP_TTL_MILLIS
        val row =
            existing?.copy(
                state = state.name,
                lastReviewedAt = now,
                skipExpiresAt = skipExpiresAt,
            ) ?: ExternalLinkEntity(
                packageName = packageName,
                state = state.name,
                repoOwner = null,
                repoName = null,
                matchSource = null,
                matchConfidence = null,
                signingFingerprint = null,
                installerKind = null,
                firstSeenAt = now,
                lastReviewedAt = now,
                skipExpiresAt = skipExpiresAt,
            )
        externalLinkDao.upsert(row)
    }

    override suspend fun unlink(packageName: String) {
        externalLinkDao.deleteByPackageName(packageName)
        candidateSnapshot.update { it - packageName }
    }

    // Match: rejected pairings persist in KSafe as package|host|owner/repo
    // lines and are filtered out of every future scan suggestion list.
    override suspend fun blacklistRepo(
        packageName: String,
        owner: String,
        repo: String,
        sourceHost: String?,
    ) {
        val entry = blacklistEntry(packageName, owner, repo, sourceHost)
        val updated = (readBlacklist() + entry).distinct()
        runCatching { ksafe.safePut(K_MATCH_BLACKLIST, updated.joinToString("\n")) }
        Logger.i { "Match: blacklisted $entry" }
    }

    override fun observeBlacklist(): Flow<List<String>> =
        ksafe.safeGetFlow(K_MATCH_BLACKLIST, "").map { raw ->
            raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }

    override suspend fun removeBlacklistEntry(entry: String) {
        val updated = readBlacklist() - entry
        runCatching { ksafe.safePut(K_MATCH_BLACKLIST, updated.joinToString("\n")) }
    }

    private suspend fun readBlacklist(): List<String> =
        runCatching { ksafe.safeGet<String>(K_MATCH_BLACKLIST, "") }
            .getOrDefault("")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun blacklistEntry(
        packageName: String,
        owner: String,
        repo: String,
        sourceHost: String?,
    ): String = "$packageName|${sourceHost ?: "github"}|${owner.lowercase()}/${repo.lowercase()}"

    private fun blacklistKey(
        packageName: String,
        suggestion: RepoMatchSuggestion,
    ): String = blacklistEntry(packageName, suggestion.owner, suggestion.repo, suggestion.sourceHost)

    override suspend fun snapshotDecision(packageName: String): ExternalDecisionSnapshot? {
        val row = externalLinkDao.get(packageName) ?: return null
        return ExternalDecisionSnapshot(
            packageName = row.packageName,
            state = runCatching { ExternalLinkState.valueOf(row.state) }.getOrNull(),
            repoOwner = row.repoOwner,
            repoName = row.repoName,
            matchSource = row.matchSource,
            matchConfidence = row.matchConfidence,
            skipExpiresAt = row.skipExpiresAt,
        )
    }

    override suspend fun restoreDecision(snapshot: ExternalDecisionSnapshot) {
        val now = nowMillis()
        val state = snapshot.state ?: ExternalLinkState.PENDING_REVIEW
        val existing = externalLinkDao.get(snapshot.packageName)
        externalLinkDao.upsert(
            (
                existing ?: ExternalLinkEntity(
                    packageName = snapshot.packageName,
                    state = state.name,
                    repoOwner = snapshot.repoOwner,
                    repoName = snapshot.repoName,
                    matchSource = snapshot.matchSource,
                    matchConfidence = snapshot.matchConfidence,
                    signingFingerprint = null,
                    installerKind = null,
                    firstSeenAt = now,
                    lastReviewedAt = now,
                    skipExpiresAt = snapshot.skipExpiresAt,
                )
            ).copy(
                state = state.name,
                repoOwner = snapshot.repoOwner,
                repoName = snapshot.repoName,
                matchSource = snapshot.matchSource,
                matchConfidence = snapshot.matchConfidence,
                skipExpiresAt = snapshot.skipExpiresAt,
                lastReviewedAt = now,
            ),
        )
    }

    override suspend fun rescanSinglePackage(packageName: String): RepoMatchResult? {
        val candidate = scanner.snapshotSingle(packageName) ?: return null
        candidateSnapshot.update { it + (packageName to candidate) }
        return resolveMatches(listOf(candidate)).firstOrNull()
    }

    override suspend fun searchRepos(query: String): Result<List<RepoMatchSuggestion>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        val capped =
            if (trimmed.length > MAX_SEARCH_QUERY_LEN) {
                trimmed.substring(0, MAX_SEARCH_QUERY_LEN)
            } else {
                trimmed
            }
        return backendClient
            .search(query = capped, platform = "android", limit = SEARCH_LIMIT)
            .map { response ->
                response.items.map { item ->
                    RepoMatchSuggestion(
                        owner = item.owner.login,
                        repo = item.name,
                        confidence = SEARCH_OVERRIDE_CONFIDENCE,
                        source = RepoMatchSource.SEARCH,
                        stars = item.stargazersCount,
                        description = item.description,
                    )
                }
            }
    }

    override suspend fun syncSigningFingerprintSeed() {
        val lastSyncedAt = runCatching { ksafe.safeGet<Long?>(K_SIGNING_SEED_SYNCED_AT, null) }.getOrNull()
        if (lastSyncedAt != null && nowMillis() - lastSyncedAt < SIGNING_SEED_SYNC_INTERVAL_MS) return
        var rowsAdded = 0
        var fetched = false
        try {
            val lastObservedAt =
                runCatching { signingFingerprintDao.lastSyncTimestamp() }
                    .getOrNull()
            var cursor: String? = null
            var pages = 0
            paging@ while (pages < MAX_SEED_PAGES) {
                pages++
                val pageResult =
                    backendClient.getSigningSeeds(
                        since = lastObservedAt,
                        cursor = cursor,
                    )
                val response =
                    pageResult.getOrElse { error ->
                        if (error is CancellationException) throw error
                        Logger.w(error) { "signing-seeds fetch failed on page $pages; aborting" }
                        break@paging
                    }
                fetched = true
                val rows =
                    response.rows.map { row ->
                        SigningFingerprintEntity(
                            fingerprint = row.fingerprint,
                            repoOwner = row.owner,
                            repoName = row.repo,
                            source = SEED_SOURCE_BACKEND,
                            observedAt = row.observedAt,
                        )
                    }
                if (rows.isNotEmpty()) {
                    runCatching { signingFingerprintDao.upsertAll(rows) }
                        .onSuccess { rowsAdded += rows.size }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            Logger.w(e) { "signing-seeds upsert failed on page $pages; continuing" }
                        }
                }
                cursor = response.nextCursor ?: break@paging
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "signing-seeds sync aborted" }
        }
        if (fetched) ksafe.safePut(K_SIGNING_SEED_SYNCED_AT, nowMillis())
    }

    override suspend fun pruneExpiredSkips() {
        externalLinkDao.pruneExpiredSkips(nowMillis())
    }

    override suspend fun isPermissionGranted(): Boolean = scanner.isPermissionGranted()

    private suspend fun markInitialScanComplete() {
        ksafe.safePut(K_INITIAL_SCAN_AT, nowMillis())
    }

    private suspend fun migrateLegacyInitialScanFlag() {
        val existing = runCatching { ksafe.safeGet<Long?>(K_INITIAL_SCAN_AT, null) }.getOrNull()
        if (existing != null) return
        val legacyValue =
            runCatching {
                legacyDataStore.data.first()[longPreferencesKey("external_import_initial_scan_at")]
            }.getOrNull() ?: return
        val putOk = ksafe.safePut(K_INITIAL_SCAN_AT, legacyValue)
        if (!putOk) return
        runCatching {
            legacyDataStore.edit { it.remove(longPreferencesKey("external_import_initial_scan_at")) }
        }
    }

    private suspend fun hasPositiveEvidence(candidate: ExternalAppCandidate): Boolean {
        if (candidate.installerKind in TRUSTED_GITHUB_INSTALLERS) return true
        if (candidate.manifestHint != null) return true
        val fp = candidate.signingFingerprint ?: return false
        return runCatching { signingFingerprintDao.lookup(fp) != null }.getOrDefault(false)
    }

    private fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

    private suspend fun forgejoSearchHosts(): List<String> {
        val canonical = listOf("codeberg.org", "gitea.com", "git.disroot.org")
        val user =
            runCatching { tweaksRepository.getCustomForgeHosts().first() }
                .getOrNull()
                .orEmpty()
        return (canonical + user).distinct().take(FORGEJO_SEARCH_MAX_HOSTS)
    }

    private fun boostSearchSuggestions(
        candidate: ExternalAppCandidate,
        suggestions: List<RepoMatchSuggestion>,
    ): List<RepoMatchSuggestion> =
        suggestions.map { suggestion ->
            val breakdown =
                RepoMatchScoring.scoreSearchSuggestion(
                    baseConfidence = suggestion.confidence,
                    packageName = candidate.packageName,
                    appLabel = candidate.appLabel,
                    installedVersionName = candidate.versionName,
                    repoOwner = suggestion.owner,
                    repoName = suggestion.repo,
                    repoDescription = suggestion.description,
                )
            Logger.d {
                "MatchScore: ${candidate.packageName} -> ${suggestion.sourceHost ?: "github"}" +
                    "/${suggestion.owner}/${suggestion.repo} base=${suggestion.confidence} " +
                    "package=${breakdown.packageScore} name=${breakdown.nameScore} " +
                    "version=${breakdown.versionScore} signature=${breakdown.signatureScore} " +
                    "final=${breakdown.confidence}"
            }
            suggestion.copy(confidence = breakdown.confidence)
        }

    private suspend fun searchForgejoHostForSuggestions(
        host: String,
        query: String,
    ): List<RepoMatchSuggestion> {
        return try {
            val client = forgejoClientRegistry.clientFor(host)
            val response =
                client
                    .searchRepositories(
                        query = query,
                        page = 1,
                        limit = FORGEJO_SEARCH_LIMIT,
                    ).getOrNull() ?: return emptyList()
            response.data
                .take(FORGEJO_SEARCH_LIMIT)
                .mapIndexed { index, repo ->
                    val confidence =
                        FORGEJO_SEARCH_BASE_CONFIDENCE -
                            (index * FORGEJO_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = repo.owner.login,
                        repo = repo.name,
                        confidence = confidence.coerceAtLeast(0.05),
                        source = RepoMatchSource.FORGEJO_SEARCH,
                        stars = repo.starsCount,
                        description = repo.description,
                        sourceHost = host,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "Forgejo search on $host for '$query' failed: ${e.message}" }
            emptyList()
        }
    }

    private suspend fun searchGithubForSuggestions(query: String): List<RepoMatchSuggestion> {
        return try {
            val safeQuery = query.trim().replace("\"", "")
            if (safeQuery.isEmpty()) return emptyList()
            val response =
                githubClient
                    .executeRequest<GithubRepoSearchResponse> {
                        get("/search/repositories") {
                            parameter("q", "\"$safeQuery\" in:name,description")
                            parameter("per_page", GITHUB_SEARCH_LIMIT)
                        }
                    }.getOrNull() ?: return emptyList()
            response.items
                .take(GITHUB_SEARCH_LIMIT)
                .mapIndexed { index, repo ->
                    val confidence =
                        GITHUB_SEARCH_BASE_CONFIDENCE -
                            (index * GITHUB_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = repo.owner.login,
                        repo = repo.name,
                        confidence = confidence.coerceAtLeast(0.05),
                        source = RepoMatchSource.GITHUB_SEARCH,
                        stars = repo.stargazersCount,
                        description = repo.description,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "GitHub search for '$query' failed: ${e.message}" }
            emptyList()
        }
    }

    private suspend fun searchGitlabForSuggestions(query: String): List<RepoMatchSuggestion> {
        return try {
            val safeQuery = query.trim().replace("\"", "")
            if (safeQuery.isEmpty()) return emptyList()
            val client = gitlabClientRegistry.clientFor(RepositoryUrlParser.GITLAB_HOST)
            val projects =
                client
                    .searchRepositories(query = safeQuery, page = 1, perPage = GITLAB_SEARCH_LIMIT)
                    .getOrNull() ?: return emptyList()
            projects
                .take(GITLAB_SEARCH_LIMIT)
                .mapIndexed { index, project ->
                    val confidence =
                        GITLAB_SEARCH_BASE_CONFIDENCE -
                            (index * GITLAB_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = project.pathWithNamespace.substringBeforeLast('/'),
                        repo = project.pathWithNamespace.substringAfterLast('/'),
                        confidence = confidence.coerceAtLeast(0.05),
                        source = RepoMatchSource.GITLAB_SEARCH,
                        stars = project.starCount,
                        description = project.description,
                        sourceHost = RepositoryUrlParser.GITLAB_HOST,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "GitLab search for '$query' failed: ${e.message}" }
            emptyList()
        }
    }

    // Anonymous GitLab search is substring-only with no relevance ranking, so a
    // low-star project can sit beyond the 5-result page. When the package names
    // its owner, try that owner's project directly instead of trusting search.
    private suspend fun lookupGitlabProjectDirect(candidate: ExternalAppCandidate): RepoMatchSuggestion? {
        val ownerHint = RepoMatchScoring.packageOwnerHint(candidate.packageName) ?: return null
        val repoName =
            RepoMatchScoring.normalizeName(candidate.appLabel).takeIf { it.isNotEmpty() } ?: return null
        return try {
            val client = gitlabClientRegistry.clientFor(RepositoryUrlParser.GITLAB_HOST)
            val project = client.getProject("$ownerHint/$repoName").getOrNull() ?: return null
            RepoMatchSuggestion(
                owner = project.pathWithNamespace.substringBeforeLast('/'),
                repo = project.pathWithNamespace.substringAfterLast('/'),
                confidence = GITLAB_SEARCH_BASE_CONFIDENCE,
                source = RepoMatchSource.GITLAB_SEARCH,
                stars = project.starCount,
                description = project.description,
                sourceHost = RepositoryUrlParser.GITLAB_HOST,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "GitLab direct lookup for '$ownerHint/$repoName' failed: ${e.message}" }
            null
        }
    }

    private suspend fun searchGitcodeForSuggestions(query: String): List<RepoMatchSuggestion> {
        return try {
            val safeQuery = query.trim().replace("\"", "")
            if (safeQuery.isEmpty()) return emptyList()
            val client =
                gitcodeClientRegistry.clientFor(RepositoryUrlParser.GITCODE_HOST)
            val projects =
                client
                    .searchRepositories(query = safeQuery, page = 1, perPage = GITCODE_SEARCH_FETCH_LIMIT)
                    .getOrNull() ?: return emptyList()
            // Mirrors and model repos are dropped before ranking so the five
            // suggestion slots go to native code repos only.
            val native =
                projects.filter {
                    !it.isGitCodeMirror() && it.isGitCodeCodeRepo() && it.hasGitCodeOwnerRepoPath()
                }
            Logger.d {
                "GitCode: match search '$query' raw=${projects.size} native=${native.size}"
            }
            native
                .take(GITCODE_SEARCH_LIMIT)
                .mapIndexed { index, project ->
                    val confidence =
                        GITCODE_SEARCH_BASE_CONFIDENCE -
                            (index * GITCODE_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = project.pathWithNamespace.substringBeforeLast('/'),
                        repo = project.pathWithNamespace.substringAfterLast('/'),
                        confidence = confidence.coerceAtLeast(0.05),
                        source = RepoMatchSource.GITCODE_SEARCH,
                        stars = project.starCount,
                        description = project.description,
                        sourceHost = RepositoryUrlParser.GITCODE_HOST,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "GitCode: match search for '$query' failed: ${e.message}" }
            emptyList()
        }
    }

    // Search ranking can bury a small native project under mirrors; when the
    // package names its owner, try that owner's project directly.
    private suspend fun lookupGitcodeProjectDirect(candidate: ExternalAppCandidate): RepoMatchSuggestion? {
        val ownerHint = RepoMatchScoring.packageOwnerHint(candidate.packageName) ?: return null
        val repoName =
            RepoMatchScoring.normalizeName(candidate.appLabel).takeIf { it.isNotEmpty() } ?: return null
        return try {
            val client =
                gitcodeClientRegistry.clientFor(RepositoryUrlParser.GITCODE_HOST)
            val project = client.getProject(ownerHint, repoName).getOrNull() ?: return null
            if (project.isGitCodeMirror() || !project.isGitCodeCodeRepo()) return null
            RepoMatchSuggestion(
                owner = project.pathWithNamespace.substringBeforeLast('/'),
                repo = project.pathWithNamespace.substringAfterLast('/'),
                confidence = GITCODE_SEARCH_BASE_CONFIDENCE,
                source = RepoMatchSource.GITCODE_SEARCH,
                stars = project.starCount,
                description = project.description,
                sourceHost = RepositoryUrlParser.GITCODE_HOST,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "GitCode: direct lookup for '$ownerHint/$repoName' failed: ${e.message}" }
            null
        }
    }

    private suspend fun searchGiteeForSuggestions(query: String): List<RepoMatchSuggestion> {
        return try {
            val safeQuery = query.trim().replace("\"", "")
            if (safeQuery.isEmpty()) return emptyList()
            val client =
                giteeClientRegistry.clientFor(RepositoryUrlParser.GITEE_HOST)
            val hits =
                client
                    .searchRepositories(query = safeQuery, page = 1, perPage = GITEE_SEARCH_FETCH_LIMIT)
                    .getOrNull() ?: return emptyList()
            // Fetch wider than the suggestion limit because hits without a
            // parseable owner and repo path map to null and are dropped
            // before ranking, so the five slots go to usable repos only.
            val summaries = hits.mapNotNull { it.toSummary(RepositoryUrlParser.GITEE_HOST) }
            Logger.d {
                "Gitee: match search '$query' raw=${hits.size} mapped=${summaries.size}"
            }
            summaries
                .take(GITEE_SEARCH_LIMIT)
                .mapIndexed { index, summary ->
                    val confidence =
                        GITEE_SEARCH_BASE_CONFIDENCE -
                            (index * GITEE_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = summary.owner.login,
                        repo = summary.name,
                        confidence = confidence.coerceAtLeast(0.05),
                        source = RepoMatchSource.GITEE_SEARCH,
                        stars = summary.stargazersCount,
                        description = summary.description,
                        sourceHost = RepositoryUrlParser.GITEE_HOST,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "Gitee: match search for '$query' failed: ${e.message}" }
            emptyList()
        }
    }

    // Search ranking can bury a small project; when the package names its
    // owner, try that owner's project directly. Detail lookup is anonymous,
    // but the caller only runs this with a token stored, since the release
    // verification that follows needs one.
    private suspend fun lookupGiteeProjectDirect(candidate: ExternalAppCandidate): RepoMatchSuggestion? {
        val ownerHint = RepoMatchScoring.packageOwnerHint(candidate.packageName) ?: return null
        val repoName =
            RepoMatchScoring.normalizeName(candidate.appLabel).takeIf { it.isNotEmpty() } ?: return null
        return try {
            val client =
                giteeClientRegistry.clientFor(RepositoryUrlParser.GITEE_HOST)
            val summary =
                client
                    .getProject(ownerHint, repoName)
                    .getOrNull()
                    ?.toSummary(RepositoryUrlParser.GITEE_HOST) ?: return null
            RepoMatchSuggestion(
                owner = summary.owner.login,
                repo = summary.name,
                confidence = GITEE_SEARCH_BASE_CONFIDENCE,
                source = RepoMatchSource.GITEE_SEARCH,
                stars = summary.stargazersCount,
                description = summary.description,
                sourceHost = RepositoryUrlParser.GITEE_HOST,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.d { "Gitee: direct lookup for '$ownerHint/$repoName' failed: ${e.message}" }
            null
        }
    }

    companion object {
        private const val K_INITIAL_SCAN_AT = "external_import_initial_scan_at"
        private const val K_MATCH_BLACKLIST = "external_import_match_blacklist"
        private const val K_SIGNING_SEED_SYNCED_AT = "signing_seed_synced_at"
        private const val SIGNING_SEED_SYNC_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val SKIP_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

        private const val FORGEJO_SEARCH_MAX_HOSTS = 5
        private const val FORGEJO_SEARCH_LIMIT = 5

        private const val FORGEJO_SEARCH_CANDIDATE_BUDGET = 12

        private const val FORGEJO_SEARCH_SKIP_THRESHOLD = 0.7

        private const val FORGEJO_SEARCH_CONCURRENCY = 8

        private const val FORGEJO_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L

        private const val FORGEJO_SEARCH_BASE_CONFIDENCE = 0.55
        private const val FORGEJO_SEARCH_RANK_DECAY = 0.08

        private const val GITHUB_SEARCH_CANDIDATE_BUDGET = 12
        private const val GITHUB_SEARCH_LIMIT = 5
        private const val GITHUB_SEARCH_CONCURRENCY = 8
        private const val GITHUB_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L
        private const val GITHUB_SEARCH_BASE_CONFIDENCE = 0.55
        private const val GITHUB_SEARCH_RANK_DECAY = 0.08

        private const val GITLAB_SEARCH_CANDIDATE_BUDGET = 12
        private const val GITLAB_SEARCH_LIMIT = 5
        private const val GITLAB_SEARCH_CONCURRENCY = 8
        private const val GITLAB_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L
        private const val GITLAB_SEARCH_BASE_CONFIDENCE = 0.55
        private const val GITLAB_SEARCH_RANK_DECAY = 0.08

        private const val GITCODE_SEARCH_CANDIDATE_BUDGET = 12
        private const val GITCODE_SEARCH_LIMIT = 5

        // Fetch wider than the suggestion limit because mirror filtering
        // discards most raw hits before ranking.
        private const val GITCODE_SEARCH_FETCH_LIMIT = 20
        private const val GITCODE_SEARCH_CONCURRENCY = 8
        private const val GITCODE_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L
        private const val GITCODE_SEARCH_BASE_CONFIDENCE = 0.55
        private const val GITCODE_SEARCH_RANK_DECAY = 0.08

        private const val GITEE_SEARCH_CANDIDATE_BUDGET = 12
        private const val GITEE_SEARCH_LIMIT = 5

        // Fetch wider than the suggestion limit because unparseable hits
        // are dropped by the mapper before ranking.
        private const val GITEE_SEARCH_FETCH_LIMIT = 20
        private const val GITEE_SEARCH_CONCURRENCY = 8
        private const val GITEE_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L
        private const val GITEE_SEARCH_BASE_CONFIDENCE = 0.55
        private const val GITEE_SEARCH_RANK_DECAY = 0.08

        private const val SIGNATURE_SUGGESTION_BOOST = 0.15

        // Search hits stay suggestions only: below the 0.85 auto-link threshold.
        private const val SEARCH_BOOST_MAX_CONFIDENCE = 0.80

        private const val RELEASE_VERIFY_BUDGET = 60
        private const val RELEASE_VERIFY_PER_CANDIDATE = 3
        private const val RELEASE_VERIFY_MIN_CONFIDENCE = 0.45
        private const val RELEASE_VERIFY_TIMEOUT_MS = 5_000L
        private const val RELEASE_VERIFY_PAGE_SIZE = 10

        private val RELEASE_VERIFY_SKIP_SOURCES =
            setOf(
                RepoMatchSource.STARRED,
                RepoMatchSource.MANIFEST,
                RepoMatchSource.FINGERPRINT,
            )
        private const val MATCH_BATCH_SIZE = 25
        private const val MATCH_BATCH_CONCURRENCY = 4
        private const val FINGERPRINT_CONFIDENCE = 0.92
        private const val SEARCH_OVERRIDE_CONFIDENCE = 0.5
        private const val SEARCH_LIMIT = 10
        private const val MAX_SEARCH_QUERY_LEN = 100
        private const val MAX_SEED_PAGES = 50
        private const val SEED_SOURCE_BACKEND = "backend_seed"

        private val TRUSTED_GITHUB_INSTALLERS =
            setOf(
                InstallerKind.STORE_OBTAINIUM,
                InstallerKind.STORE_FDROID,
            )
    }
}
