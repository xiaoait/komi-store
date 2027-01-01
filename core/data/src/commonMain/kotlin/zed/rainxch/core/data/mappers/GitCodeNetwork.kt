package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.AssetNetwork
import zed.rainxch.core.data.dto.GitCodeProjectNetwork
import zed.rainxch.core.data.dto.GitCodeReleaseNetwork
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.utils.RepoIdCodec

// GitHub mirror entries dominate GitCode search and would duplicate GitHub
// results under a second label, so every search and match path drops them
// before release verification spends calls on them.
fun GitCodeProjectNetwork.isGitCodeMirror(): Boolean =
    projectType == "gh_mirrors" ||
        projectType == "hf_mirrors" ||
        pathWithNamespace.startsWith("gh_mirrors/", ignoreCase = true)

// Model and dataset repos share the search index with code repos; only code
// repos can carry installable releases. A missing repo_type is kept, since
// older index rows omit it.
fun GitCodeProjectNetwork.isGitCodeCodeRepo(): Boolean = repoType == null || repoType == "repo"

// Release endpoints take exactly owner/repo; deeper paths are mirror or
// group layouts the API cannot address, so they never reach verification.
fun GitCodeProjectNetwork.hasGitCodeOwnerRepoPath(): Boolean = pathWithNamespace.count { it == '/' } == 1

fun GitCodeProjectNetwork.toSummary(sourceHost: String): GithubRepoSummary {
    val ownerPath = pathWithNamespace.substringBeforeLast('/', "")
    val rawAvatar = avatarUrl?.takeIf { it.isNotBlank() }
    val absoluteAvatar =
        when {
            rawAvatar == null -> ""
            rawAvatar.startsWith("/") -> "https://$sourceHost$rawAvatar"
            else -> rawAvatar
        }
    val webUrl = webUrl.ifBlank { "https://$sourceHost/$pathWithNamespace" }
    return GithubRepoSummary(
        id = RepoIdCodec.encode(sourceHost, id.toLongOrNull() ?: stableGitCodeId(pathWithNamespace)),
        // Name is the path segment, never the display name, so detail lookup
        // by owner/name resolves on the API exactly as stored.
        name = pathWithNamespace.substringAfterLast('/'),
        fullName = pathWithNamespace,
        owner =
            GithubUser(
                id = 0,
                login = ownerPath,
                avatarUrl = absoluteAvatar,
                htmlUrl = "https://$sourceHost/$ownerPath",
            ),
        description = description,
        defaultBranch = defaultBranch ?: "main",
        htmlUrl = webUrl,
        stargazersCount = starCount,
        forksCount = forksCount,
        language = language?.takeIf { it.isNotBlank() } ?: mainLanguage?.takeIf { it.isNotBlank() },
        topics = null,
        releasesUrl = "$webUrl/releases",
        updatedAt = lastActivityAt ?: updatedAt ?: "",
        isFork = false,
        sourceHost = sourceHost,
        topicCodes = emptyList(),
    )
}

fun GitCodeReleaseNetwork.toReleaseNetwork(projectWebUrl: String): ReleaseNetwork {
    val attachAssets =
        assets
            .filter { it.type != "source" }
            .mapNotNull { asset ->
                val downloadUrl = asset.downloadUrl ?: return@mapNotNull null
                if (asset.name.isBlank()) return@mapNotNull null
                AssetNetwork(
                    id = asset.id ?: stableGitCodeId(downloadUrl),
                    name = asset.name,
                    contentType = gitCodeContentTypeFor(asset.name),
                    size = asset.size ?: 0,
                    downloadUrl = downloadUrl,
                )
            }
    val sourceAssets = assets.filter { it.type == "source" }
    return ReleaseNetwork(
        id = stableGitCodeId("$projectWebUrl#$tagName"),
        tagName = tagName,
        name = name,
        draft = false,
        prerelease = prerelease,
        author = null,
        // GitCode releases carry created_at only; publishedAt mirrors it so
        // ordering and latest-release picks behave like the other forges.
        publishedAt = createdAt,
        createdAt = createdAt,
        body = body,
        tarballUrl =
            sourceAssets.firstOrNull { it.name.endsWith(".tar.gz") }?.downloadUrl ?: "",
        zipballUrl =
            sourceAssets.firstOrNull { it.name.endsWith(".zip") }?.downloadUrl ?: "",
        htmlUrl = "$projectWebUrl/releases/tag/$tagName",
        assets = attachAssets,
    )
}

private fun gitCodeContentTypeFor(name: String): String? =
    if (name.endsWith(".apk", ignoreCase = true)) {
        "application/vnd.android.package-archive"
    } else {
        null
    }

fun stableGitCodeId(seed: String): Long = seed.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL
