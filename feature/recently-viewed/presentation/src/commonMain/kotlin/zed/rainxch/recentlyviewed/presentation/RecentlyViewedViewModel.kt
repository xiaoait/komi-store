package zed.rainxch.recentlyviewed.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.presentation.utils.TimeZoneChangeSignal
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.util.CardDescriptionTranslator
import zed.rainxch.recentlyviewed.presentation.mappers.toRecentlyViewedRepoUi

class RecentlyViewedViewModel(
    private val seenReposRepository: SeenReposRepository,
    private val tweaksRepository: TweaksRepository,
    private val translationRepository: TranslationRepository,
    private val logger: KomiStoreLogger,
) : ViewModel() {
    private val cardTranslator =
        CardDescriptionTranslator(
            scope = viewModelScope,
            surface = "recently-viewed",
            tweaksRepository = tweaksRepository,
            translationRepository = translationRepository,
            logger = logger,
            cards = { _state.value.repositories.map { it.repoId to it.repoDescription } },
            apply = { applyTranslations() },
        )
    private var hasLoadedInitialData = false

    private val _state = MutableStateFlow(RecentlyViewedState())
    val state =
        _state
            .onStart {
                if (!hasLoadedInitialData) {
                    cardTranslator.observeSetting()
                    loadRecentlyViewed()
                    hasLoadedInitialData = true
                }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = RecentlyViewedState(),
            )

    private fun loadRecentlyViewed() {
        viewModelScope.launch {
            combine(
                seenReposRepository.getAllSeenRepos(),
                TimeZoneChangeSignal.revision,
            ) { repos, _ -> repos }
                .map { repos -> repos.map { it.toRecentlyViewedRepoUi() } }
                .flowOn(Dispatchers.Default)
                .collect { repos ->
                    _state.update {
                        it.copy(
                            repositories =
                                repos
                                    .map { repo ->
                                        repo.copy(repoDescription = cardTranslator.translatedFor(repo.repoId, repo.repoDescription))
                                    }.toImmutableList(),
                        )
                    }
                    cardTranslator.translateVisible()
                }
        }
    }

    fun onAction(action: RecentlyViewedAction) {
        when (action) {
            RecentlyViewedAction.OnNavigateBackClick -> {}

            is RecentlyViewedAction.OnRepositoryClick -> {}

            is RecentlyViewedAction.OnDeveloperProfileClick -> {}

            is RecentlyViewedAction.OnRemoveFromHistory -> {
                viewModelScope.launch {
                    seenReposRepository.removeFromHistory(action.repo.repoId)
                }
            }

            RecentlyViewedAction.OnClearAllHistory -> {
                viewModelScope.launch {
                    seenReposRepository.clearAll()
                }
            }
        }
    }

    // Card descriptions follow the auto-translate setting on every list
    // surface. This page had no translation wiring at all, so non Chinese
    // descriptions stayed raw here while search and feed translated.

    private fun applyTranslations() {
        _state.update { current ->
            current.copy(
                repositories =
                    current.repositories
                        .map { repo ->
                            repo.copy(
                                repoDescription =
                                    cardTranslator.translatedFor(
                                        repo.repoId,
                                        cardTranslator.originalFor(repo.repoId) ?: repo.repoDescription,
                                    ),
                            )
                        }.toImmutableList(),
            )
        }
    }
}
