package zed.rainxch.details.presentation.whatsnew

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.details.domain.model.TranslationFailedException
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.model.WhatsNewReleaseUi
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.no_release_notes
import zed.rainxch.githubstore.core.presentation.res.translation_failed
import zed.rainxch.githubstore.core.presentation.res.translation_failed_with_reason

class DetailsWhatsNewViewModel(
    private val repositoryId: Long,
    private val owner: String,
    private val repo: String,
    private val sourceHost: String?,
    private val detailsRepository: DetailsRepository,
    private val translationRepository: TranslationRepository,
) : ViewModel() {
    private val _state =
        MutableStateFlow(
            DetailsWhatsNewState(deviceLanguageCode = translationRepository.getDeviceLanguageCode()),
        )
    val state = _state.asStateFlow()

    private var rawReleases: List<GithubRelease> = emptyList()
    private var noReleaseNotes: String = ""
    private val releaseTranslations = mutableMapOf<Long, TranslationState>()
    private val translationJobs = mutableMapOf<Long, Job>()

    init {
        load()
    }

    fun retry() {
        load()
    }

    fun translate(
        releaseId: Long,
        targetLanguageCode: String,
    ) {
        val body = rawReleases.firstOrNull { it.id == releaseId }?.description.orEmpty()
        if (body.isBlank()) return
        val displayName = SupportedLanguages.all.firstOrNull { it.code == targetLanguageCode }?.displayName
        releaseTranslations[releaseId] =
            (releaseTranslations[releaseId] ?: TranslationState()).copy(
                isTranslating = true,
                targetLanguageCode = targetLanguageCode,
                targetLanguageDisplayName = displayName,
                error = null,
            )
        rebuild()
        translationJobs[releaseId]?.cancel()
        translationJobs[releaseId] =
            viewModelScope.launch {
                try {
                    val result = translationRepository.translate(body, targetLanguageCode)
                    releaseTranslations[releaseId] =
                        (releaseTranslations[releaseId] ?: TranslationState()).copy(
                            isTranslating = false,
                            translatedText = result.translatedText,
                            isShowingTranslation = true,
                            detectedSourceLanguage = result.detectedSourceLanguage,
                            provider = result.provider,
                            error = null,
                        )
                    rebuild()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failureText =
                        if (e is TranslationFailedException) {
                            getString(Res.string.translation_failed_with_reason, e.reason)
                        } else {
                            getString(Res.string.translation_failed)
                        }
                    releaseTranslations[releaseId] =
                        (releaseTranslations[releaseId] ?: TranslationState()).copy(
                            isTranslating = false,
                            error = failureText,
                        )
                    rebuild()
                }
            }
    }

    fun toggleTranslation(releaseId: Long) {
        val current = releaseTranslations[releaseId] ?: return
        releaseTranslations[releaseId] = current.copy(isShowingTranslation = !current.isShowingTranslation)
        rebuild()
    }

    fun clearTranslation(releaseId: Long) {
        translationJobs[releaseId]?.cancel()
        translationJobs.remove(releaseId)
        releaseTranslations.remove(releaseId)
        rebuild()
    }

    fun showLanguagePicker() {
        _state.update {
            it.copy(
                isLanguagePickerVisible = true,
                languagePickerQuery = "",
                filteredLanguages = SupportedLanguages.all.toImmutableList(),
            )
        }
    }

    fun dismissLanguagePicker() {
        _state.update { it.copy(isLanguagePickerVisible = false) }
    }

    fun onLanguageQueryChange(query: String) {
        val filtered =
            if (query.isBlank()) {
                SupportedLanguages.all
            } else {
                SupportedLanguages.all.filter {
                    it.displayName.contains(query, ignoreCase = true) ||
                        it.code.contains(query, ignoreCase = true)
                }
            }
        _state.update { it.copy(languagePickerQuery = query, filteredLanguages = filtered.toImmutableList()) }
    }

    private fun load() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, errorMessage = null) }
            if (noReleaseNotes.isBlank()) noReleaseNotes = getString(Res.string.no_release_notes)
            runCatching {
                val resolved =
                    if (owner.isNotBlank() && repo.isNotBlank()) {
                        detailsRepository.getRepositoryByOwnerAndName(owner, repo, sourceHost)
                    } else {
                        detailsRepository.getRepositoryById(repositoryId)
                    }
                val releases =
                    detailsRepository.getAllReleases(
                        owner = resolved.owner.login,
                        repo = resolved.name,
                        defaultBranch = resolved.defaultBranch,
                        sourceHost = sourceHost,
                    )
                resolved to releases
            }.onSuccess { (resolved, releases) ->
                rawReleases = releases
                _state.update { it.copy(isLoading = false, repoName = resolved.name) }
                rebuild()
            }.onFailure { _ ->
                _state.update { it.copy(isLoading = false, errorMessage = getString(Res.string.failed_to_load)) }
            }
        }
    }

    private fun rebuild() {
        val releases =
            rawReleases
                .map { release ->
                    val translation = releaseTranslations[release.id] ?: TranslationState()
                    val body =
                        translation.translatedText
                            ?.takeIf { translation.isShowingTranslation }
                            ?: release.description?.takeIf { it.isNotBlank() }
                            ?: noReleaseNotes
                    WhatsNewReleaseUi(
                        id = release.id,
                        tagName = release.tagName,
                        publishedDate = formatIsoDateOrRaw(release.publishedAt),
                        body = body,
                        translation = translation,
                    )
                }.toImmutableList()
        _state.update { it.copy(releases = releases) }
    }
}
