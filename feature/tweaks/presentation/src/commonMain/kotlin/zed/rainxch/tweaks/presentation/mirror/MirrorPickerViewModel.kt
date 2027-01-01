package zed.rainxch.tweaks.presentation.mirror

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.NetworkKind
import zed.rainxch.core.domain.model.mirror.fastestReleaseMirror
import zed.rainxch.core.domain.network.NetworkKindProvider
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_https
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_template
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class MirrorPickerViewModel(
    private val mirrorRepository: MirrorRepository,
    private val testHttpClient: HttpClient,
    private val logger: KomiStoreLogger,
    private val networkKindProvider: NetworkKindProvider? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(MirrorPickerState())
    val state = _state.asStateFlow()

    private val _events = Channel<MirrorPickerEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        viewModelScope.launch {
            combine(
                mirrorRepository.observeCatalog(),
                mirrorRepository.observePreference(),
                mirrorRepository.observeMeasuredLatencies(),
            ) { catalog, pref, latencies ->
                Triple(catalog, pref, latencies)
            }.collect { (catalog, pref, latencies) ->
                _state.update {
                    it.copy(mirrors = catalog, preference = pref, measuredLatencies = latencies)
                }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeAutoMode().collect { auto ->
                _state.update { it.copy(autoMode = auto) }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeSpeedRecords().collect { records ->
                val network = networkKindProvider?.current() ?: NetworkKind.OTHER
                val speeds =
                    records
                        .filter { it.network == network }
                        .associate { it.mirrorId to it.bytesPerSecond }
                _state.update { it.copy(speedBytesPerSecond = speeds) }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeMaxConcurrentDownloads().collect { count ->
                _state.update { it.copy(maxConcurrentDownloads = count) }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeSegmentThreads().collect { count ->
                _state.update { it.copy(segmentThreads = count) }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeRaceMode().collect { enabled ->
                _state.update { it.copy(raceMode = enabled) }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeRemovedNotices().collect { notice ->
                _events.send(MirrorPickerEvent.MirrorRemovedNotice(notice.displayName))
            }
        }
        measureLatencies()
    }

    fun onAction(action: MirrorPickerAction) {
        when (action) {
            MirrorPickerAction.OnNavigateBack -> {}

            is MirrorPickerAction.OnSelectMirror -> {
                selectMirror(action.mirror)
            }

            MirrorPickerAction.OnCustomMirrorClicked -> {
                _state.update {
                    it.copy(
                        isCustomDialogVisible = true,
                        customDraft = "",
                        customDraftError = null,
                    )
                }
            }

            is MirrorPickerAction.OnCustomDraftChanged -> {
                updateDraft(action.value)
            }

            MirrorPickerAction.OnCustomMirrorConfirm -> {
                confirmCustom()
            }

            MirrorPickerAction.OnCustomMirrorDismiss -> {
                _state.update { it.copy(isCustomDialogVisible = false) }
            }

            MirrorPickerAction.OnMeasureLatencies -> {
                measureLatencies(force = true)
            }

            MirrorPickerAction.OnAutoPickFastest -> {
                pickFastest()
            }

            MirrorPickerAction.OnTestConnection -> {
                runTest()
            }

            MirrorPickerAction.OnRefreshCatalog -> {
                refresh()
            }

            is MirrorPickerAction.OnAutoModeChanged -> {
                viewModelScope.launch { mirrorRepository.setAutoMode(action.enabled) }
            }

            MirrorPickerAction.OnMeasureSpeeds -> {
                measureSpeeds()
            }

            MirrorPickerAction.OnCycleMaxConcurrent -> {
                val next =
                    if (state.value.maxConcurrentDownloads >= 4) {
                        1
                    } else {
                        state.value.maxConcurrentDownloads + 1
                    }
                viewModelScope.launch { mirrorRepository.setMaxConcurrentDownloads(next) }
            }

            MirrorPickerAction.OnCycleSegmentThreads -> {
                val steps = listOf(0, 1, 2, 4, 6, 8, 12, 16)
                val next = steps[(steps.indexOf(state.value.segmentThreads) + 1) % steps.size]
                viewModelScope.launch { mirrorRepository.setSegmentThreads(next) }
            }

            is MirrorPickerAction.OnRaceModeChanged -> {
                viewModelScope.launch { mirrorRepository.setRaceMode(action.enabled) }
            }

            MirrorPickerAction.OnDeployYourOwnClicked -> {
                viewModelScope.launch {
                    _events.send(MirrorPickerEvent.OpenUrl("https://github.com/hunshcn/gh-proxy"))
                }
            }
        }
    }

    private fun selectMirror(mirror: MirrorConfig) {
        viewModelScope.launch {
            // Mirror: tapping a line is a manual choice, so auto turns off.
            // Leaving auto on made the radio look selected while downloads
            // actually used a different line.
            if (state.value.autoMode) mirrorRepository.setAutoMode(false)
            mirrorRepository.setPreference(preferenceFor(mirror))
        }
    }

    private fun preferenceFor(mirror: MirrorConfig): MirrorPreference =
        if (mirror.id == "direct") {
            MirrorPreference.Direct
        } else {
            MirrorPreference.Selected(mirror.id)
        }

    private fun updateDraft(value: String) {
        val error =
            when {
                value.isBlank() -> null
                !value.startsWith("https://") -> Res.string.mirror_custom_validation_https
                value.split("{url}").size - 1 != 1 -> Res.string.mirror_custom_validation_template
                else -> null
            }
        _state.update { it.copy(customDraft = value, customDraftError = error) }
    }

    private fun confirmCustom() {
        val draft = state.value.customDraft
        val error = state.value.customDraftError
        if (draft.isBlank() || error != null) return
        viewModelScope.launch {
            mirrorRepository.setPreference(MirrorPreference.Custom(draft))
            _state.update {
                it.copy(
                    isCustomDialogVisible = false,
                    customDraft = "",
                    customDraftError = null,
                )
            }
        }
    }

    private fun measureLatencies(force: Boolean = false) {
        viewModelScope.launch {
            if (!force && state.value.measuredLatencies.isNotEmpty()) return@launch
            _state.update { it.copy(isMeasuringLatencies = true) }
            mirrorRepository.measureLatencies()
            _state.update { it.copy(isMeasuringLatencies = false) }
        }
    }

    private fun measureSpeeds() {
        viewModelScope.launch {
            _state.update { it.copy(isMeasuringSpeeds = true) }
            val network = networkKindProvider?.current() ?: NetworkKind.OTHER
            mirrorRepository.measureSpeeds(network)
            _state.update { it.copy(isMeasuringSpeeds = false) }
        }
    }

    private fun pickFastest() {
        viewModelScope.launch {
            _state.update { it.copy(isMeasuringSpeeds = true) }
            val network = networkKindProvider?.current() ?: NetworkKind.OTHER
            val measured = mirrorRepository.measureSpeeds(network).getOrDefault(emptyMap())
            _state.update { it.copy(isMeasuringSpeeds = false) }
            val fastest =
                state.value.mirrors
                    .mapNotNull { mirror -> measured[mirror.id]?.let { mirror to it } }
                    .maxByOrNull { it.second }
            if (fastest == null) {
                _events.send(MirrorPickerEvent.NoMirrorResponded)
                return@launch
            }
            mirrorRepository.setPreference(preferenceFor(fastest.first))
            _events.send(
                MirrorPickerEvent.FastestMirrorChosen(
                    displayName = fastest.first.name,
                    speedLabel = formatMbps(fastest.second),
                ),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTest() {
        viewModelScope.launch {
            _state.update { it.copy(isTesting = true, testResult = null) }
            val template =
                when (val pref = state.value.preference) {
                    MirrorPreference.Direct -> {
                        null
                    }

                    is MirrorPreference.Custom -> {
                        pref.template
                    }

                    is MirrorPreference.Selected -> {
                        state.value.mirrors
                            .firstOrNull { it.id == pref.id }
                            ?.urlTemplate
                    }
                }
            val targetUrl = MirrorRewriter.probeUrl(template)

            val testResult: TestResult =
                withTimeoutOrNull(5_000L.milliseconds) {
                    try {
                        val mark = TimeSource.Monotonic.markNow()
                        val response = testHttpClient.get(targetUrl)
                        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                        val status = response.status.value
                        if (status in 200..299) {
                            TestResult.Success(elapsedMs)
                        } else {
                            TestResult.HttpError(status)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: UnresolvedAddressException) {
                        TestResult.DnsFailure
                    } catch (e: Exception) {
                        logger.error("MirrorPickerViewModel: mirror test failed for $targetUrl", e)
                        TestResult.Other
                    }
                } ?: TestResult.Timeout

            _state.update { it.copy(isTesting = false, testResult = testResult) }
        }
    }

    private fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(isRefreshing = true) }
            mirrorRepository.refreshCatalog()
            _state.update { it.copy(isRefreshing = false) }
        }
    }
}

internal fun formatMbps(bytesPerSecond: Long): String {
    val mbps = bytesPerSecond / 1048576.0
    val whole = mbps.toInt()
    val tenth = ((mbps - whole) * 10).toInt()
    return "$whole.$tenth"
}
