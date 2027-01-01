package zed.rainxch.core.data.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// The public search index answers in Elasticsearch shape: every field value
// is a single element array, and identity lives in the url path segments.
// The title field is a display string whose owner part can differ from the
// url owner, so nothing may derive owner or repo from it.
@Serializable
data class GiteeSearchFieldsNetwork(
    @SerialName("path") val path: List<String> = emptyList(),
    @SerialName("title") val title: List<String> = emptyList(),
    @SerialName("url") val url: List<String> = emptyList(),
    @SerialName("id") val id: List<Long> = emptyList(),
    @SerialName("count.star") val starCount: List<Int> = emptyList(),
    @SerialName("count.fork") val forkCount: List<Int> = emptyList(),
    @SerialName("description") val description: List<String> = emptyList(),
    @SerialName("license") val license: List<String> = emptyList(),
    @SerialName("langs") val langs: List<String> = emptyList(),
    @SerialName("last_push_at") val lastPushAt: List<String> = emptyList(),
    @SerialName("fork") val fork: List<Int> = emptyList(),
    @SerialName("owner.path.keyword") val ownerPath: List<String> = emptyList(),
)

@Serializable
data class GiteeSearchHitNetwork(
    @SerialName("_id") val hitId: String? = null,
    @SerialName("fields") val fields: GiteeSearchFieldsNetwork = GiteeSearchFieldsNetwork(),
)

@Serializable
data class GiteeSearchTotalNetwork(
    @SerialName("value") val value: Int = 0,
    @SerialName("relation") val relation: String? = null,
)

@Serializable
data class GiteeSearchHitsNetwork(
    @SerialName("total") val total: GiteeSearchTotalNetwork = GiteeSearchTotalNetwork(),
    @SerialName("hits") val hits: List<GiteeSearchHitNetwork> = emptyList(),
)

@Serializable
data class GiteeSearchResponse(
    @SerialName("took") val took: Int? = null,
    @SerialName("hits") val hits: GiteeSearchHitsNetwork = GiteeSearchHitsNetwork(),
)

@Serializable
data class GiteeUserNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("login") val login: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
)

@Serializable
data class GiteeNamespaceNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("path") val path: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("type") val type: String? = null,
)

// The detail endpoint is anonymous. Its name field is a display name that
// can differ from path, and html_url carries a .git suffix; the mapper
// owns both corrections. License arrives as a plain string here, unlike
// the object shape other forges use, but it is kept as a raw element so a
// shape change cannot fail the whole detail decode.
@Serializable
data class GiteeRepoNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("full_name") val fullName: String? = null,
    @SerialName("path") val path: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("owner") val owner: GiteeUserNetwork? = null,
    @SerialName("namespace") val namespace: GiteeNamespaceNetwork? = null,
    @SerialName("description") val description: String? = null,
    @SerialName("default_branch") val defaultBranch: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("stargazers_count") val stargazersCount: Int = 0,
    @SerialName("watchers_count") val watchersCount: Int = 0,
    @SerialName("forks_count") val forksCount: Int = 0,
    @SerialName("open_issues_count") val openIssuesCount: Int = 0,
    @SerialName("license") val license: JsonElement? = null,
    @SerialName("language") val language: String? = null,
    @SerialName("pushed_at") val pushedAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("fork") val fork: Boolean? = null,
)

// Release and attach file shapes are GitHub shaped but were not verified
// live, since anonymous releases are hidden and no token was available.
// Every field stays nullable or defaulted, and both download url spellings
// are accepted, so an unexpected shape degrades to missing assets instead
// of a failed decode.
@Serializable
data class GiteeReleaseAssetNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("type") val type: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
    @SerialName("content_type") val contentType: String? = null,
)

@Serializable
data class GiteeAttachFileNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
    @SerialName("url") val url: String? = null,
)

@Serializable
data class GiteeReleaseNetwork(
    @SerialName("id") val id: Long? = null,
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("name") val name: String? = null,
    @SerialName("body") val body: String? = null,
    @SerialName("draft") val draft: Boolean? = null,
    @SerialName("prerelease") val prerelease: Boolean? = null,
    @SerialName("author") val author: GiteeUserNetwork? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("tarball_url") val tarballUrl: String? = null,
    @SerialName("zipball_url") val zipballUrl: String? = null,
    @SerialName("assets") val assets: List<GiteeReleaseAssetNetwork> = emptyList(),
)

@Serializable
data class GiteeReadmeNetwork(
    @SerialName("type") val type: String? = null,
    @SerialName("encoding") val encoding: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("path") val path: String? = null,
    @SerialName("content") val content: String? = null,
)
