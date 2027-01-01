package zed.rainxch.core.data.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitCodeLicenseNetwork(
    @SerialName("key") val key: String? = null,
)

@Serializable
data class GitCodeProjectNetwork(
    @SerialName("id") val id: String = "",
    @SerialName("name") val name: String = "",
    @SerialName("path") val path: String? = null,
    @SerialName("path_with_namespace") val pathWithNamespace: String = "",
    @SerialName("description") val description: String? = null,
    @SerialName("default_branches") val defaultBranch: String? = null,
    @SerialName("web_url") val webUrl: String = "",
    @SerialName("star_count") val starCount: Int = 0,
    @SerialName("forks_count") val forksCount: Int = 0,
    @SerialName("language") val language: String? = null,
    @SerialName("main_language") val mainLanguage: String? = null,
    @SerialName("license") val license: GitCodeLicenseNetwork? = null,
    @SerialName("project_type") val projectType: String? = null,
    @SerialName("repo_type") val repoType: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("visibility") val visibility: String? = null,
    @SerialName("archived") val archived: Boolean? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("last_activity_at") val lastActivityAt: String? = null,
)

@Serializable
data class GitCodeSearchResponse(
    @SerialName("page_num") val pageNum: Int = 1,
    @SerialName("page_size") val pageSize: Int = 0,
    @SerialName("total") val total: Int = 0,
    @SerialName("page_count") val pageCount: Int = 0,
    @SerialName("content") val content: List<GitCodeProjectNetwork> = emptyList(),
)

@Serializable
data class GitCodeReleaseAuthorNetwork(
    @SerialName("id") val id: String = "",
    @SerialName("login") val login: String = "",
    @SerialName("name") val name: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
)

@Serializable
data class GitCodeReleaseAssetNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("name") val name: String = "",
    @SerialName("type") val type: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("browser_download_url") val downloadUrl: String? = null,
)

@Serializable
data class GitCodeReleaseNetwork(
    @SerialName("tag_name") val tagName: String,
    @SerialName("name") val name: String? = null,
    @SerialName("body") val body: String? = null,
    @SerialName("prerelease") val prerelease: Boolean? = null,
    @SerialName("author") val author: GitCodeReleaseAuthorNetwork? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("assets") val assets: List<GitCodeReleaseAssetNetwork> = emptyList(),
)

@Serializable
data class GitCodeUserNetwork(
    @SerialName("login") val login: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
)
