package zed.rainxch.core.data.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitLabNamespaceNetwork(
    @SerialName("id") val id: Long = 0,
    @SerialName("name") val name: String? = null,
    @SerialName("path") val path: String? = null,
    @SerialName("full_path") val fullPath: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
)

@Serializable
data class GitLabForkedFromNetwork(
    @SerialName("id") val id: Long = 0,
)

@Serializable
data class GitLabProjectNetwork(
    @SerialName("id") val id: Long,
    @SerialName("name") val name: String,
    @SerialName("path") val path: String? = null,
    @SerialName("path_with_namespace") val pathWithNamespace: String,
    @SerialName("description") val description: String? = null,
    @SerialName("default_branch") val defaultBranch: String? = null,
    @SerialName("web_url") val webUrl: String,
    @SerialName("star_count") val starCount: Int = 0,
    @SerialName("forks_count") val forksCount: Int = 0,
    @SerialName("open_issues_count") val openIssuesCount: Int = 0,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("namespace") val namespace: GitLabNamespaceNetwork? = null,
    @SerialName("tag_list") val tagList: List<String> = emptyList(),
    @SerialName("visibility") val visibility: String? = null,
    @SerialName("archived") val archived: Boolean = false,
    @SerialName("last_activity_at") val lastActivityAt: String? = null,
    @SerialName("forked_from_project") val forkedFromProject: GitLabForkedFromNetwork? = null,
)

@Serializable
data class GitLabReleaseAssetLinkNetwork(
    @SerialName("id") val id: Long = 0,
    @SerialName("name") val name: String = "",
    @SerialName("url") val url: String? = null,
    @SerialName("direct_asset_url") val directAssetUrl: String? = null,
    @SerialName("direct_asset_path") val directAssetPath: String? = null,
    @SerialName("link_type") val linkType: String? = null,
)

@Serializable
data class GitLabReleaseAssetSourceNetwork(
    @SerialName("format") val format: String? = null,
    @SerialName("url") val url: String? = null,
)

@Serializable
data class GitLabReleaseAssetsNetwork(
    @SerialName("count") val count: Int = 0,
    @SerialName("sources") val sources: List<GitLabReleaseAssetSourceNetwork> = emptyList(),
    @SerialName("links") val links: List<GitLabReleaseAssetLinkNetwork> = emptyList(),
)

@Serializable
data class GitLabReleaseLinksNetwork(
    @SerialName("self") val self: String? = null,
)

@Serializable
data class GitLabReleaseNetwork(
    @SerialName("tag_name") val tagName: String,
    @SerialName("name") val name: String? = null,
    @SerialName("description") val description: String? = null,
    @SerialName("released_at") val releasedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("upcoming_release") val upcomingRelease: Boolean? = null,
    @SerialName("assets") val assets: GitLabReleaseAssetsNetwork? = null,
    @SerialName("_links") val links: GitLabReleaseLinksNetwork? = null,
)
