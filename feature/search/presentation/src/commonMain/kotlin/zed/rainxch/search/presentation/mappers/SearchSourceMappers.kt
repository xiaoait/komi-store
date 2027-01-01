package zed.rainxch.search.presentation.mappers

import zed.rainxch.domain.model.SearchSource
import zed.rainxch.search.presentation.model.SearchSourceUi

fun SearchSourceUi.toDomain(): SearchSource =
    when (this) {
        SearchSourceUi.GitHub -> SearchSource.GitHub
        SearchSourceUi.GitLab -> SearchSource.GitLab
        SearchSourceUi.GitCode -> SearchSource.GitCode
        SearchSourceUi.Gitee -> SearchSource.Gitee
        SearchSourceUi.Codeberg -> SearchSource.Codeberg
        is SearchSourceUi.CustomForge -> SearchSource.Forgejo(host)
    }
