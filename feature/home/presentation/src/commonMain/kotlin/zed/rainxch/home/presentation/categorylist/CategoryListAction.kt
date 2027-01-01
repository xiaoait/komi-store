package zed.rainxch.home.presentation.categorylist

import zed.rainxch.core.presentation.model.GithubRepoSummaryUi

sealed interface CategoryListAction {
    data object OnNavigateBack : CategoryListAction

    data object OnLoadMore : CategoryListAction

    data object OnRefresh : CategoryListAction

    data class OnRepoClick(
        val repo: GithubRepoSummaryUi,
    ) : CategoryListAction
}
