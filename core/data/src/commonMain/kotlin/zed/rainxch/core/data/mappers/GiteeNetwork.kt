package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.AssetNetwork
import zed.rainxch.core.data.dto.GiteeAttachFileNetwork
import zed.rainxch.core.data.dto.GiteeReleaseAssetNetwork
import zed.rainxch.core.data.dto.GiteeReleaseNetwork
import zed.rainxch.core.data.dto.GiteeRepoNetwork
import zed.rainxch.core.data.dto.GiteeSearchHitNetwork
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.utils.RepoIdCodec

// Identity comes from the url path segments only. The title field is a
// display string whose owner part can differ from the url owner, and the
// path field shape is not trusted either, so a hit without a parseable
// owner and repo in its url maps to null and callers drop it.
fun GiteeSearchHitNetwork.toSummary(sourceHost: String): GithubRepoSummary? {
    val segments =
        fields.url
            .firstOrNull()
            ?.substringAfter("://", "")
            ?.split('/')
            ?.filter { it.isNotBlank() }
            ?: return null
    if (segments.size < 3) return null
    val ownerPath = segments[1]
    val repoPath = segments[2].removeSuffix(".git")
    if (ownerPath.isBlank() || repoPath.isBlank()) return null
    val fullName = "$ownerPath/$repoPath"
    val htmlUrl = "https://$sourceHost/$fullName"
    return GithubRepoSummary(
        id =
            RepoIdCodec.encode(
                sourceHost,
                fields.id.firstOrNull() ?: stableGiteeId(fullName),
            ),
        // Name is the path segment, never a display name, so detail lookup
        // by owner and name resolves on the API exactly as stored.
        name = repoPath,
        fullName = fullName,
        owner =
            GithubUser(
                id = 0,
                login = ownerPath,
                // The search index carries no avatar; the detail endpoint
                // fills it in when the repo is opened.
                avatarUrl = "",
                htmlUrl = "https://$sourceHost/$ownerPath",
            ),
        description = fields.description.firstOrNull()?.takeIf { it.isNotBlank() },
        defaultBranch = "main",
        htmlUrl = htmlUrl,
        stargazersCount = fields.starCount.firstOrNull() ?: 0,
        forksCount = fields.forkCount.firstOrNull() ?: 0,
        language = fields.langs.firstOrNull()?.takeIf { it.isNotBlank() },
        topics = null,
        releasesUrl = "$htmlUrl/releases",
        updatedAt = fields.lastPushAt.firstOrNull() ?: "",
        isFork = (fields.fork.firstOrNull() ?: 0) == 1,
        sourceHost = sourceHost,
        topicCodes = emptyList(),
    )
}

fun GiteeRepoNetwork.toSummary(sourceHost: String): GithubRepoSummary {
    val ownerPath =
        owner?.login?.takeIf { it.isNotBlank() }
            ?: fullName?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
            ?: namespace?.path?.takeIf { it.isNotBlank() }
            ?: ""
    // Name is the path segment, never the display name field, which can
    // differ and would break detail lookup by owner and name.
    val repoPath =
        path?.takeIf { it.isNotBlank() }
            ?: fullName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: ""
    val fullName = if (ownerPath.isNotBlank()) "$ownerPath/$repoPath" else repoPath
    // The detail html_url carries a .git suffix that no other forge puts
    // on the web url, so it is stripped before the url is stored or shown.
    val htmlUrl =
        htmlUrl?.takeIf { it.isNotBlank() }?.removeSuffix(".git")
            ?: "https://$sourceHost/$fullName"
    val rawAvatar = owner?.avatarUrl?.takeIf { it.isNotBlank() }
    val absoluteAvatar =
        when {
            rawAvatar == null -> ""
            rawAvatar.startsWith("/") -> "https://$sourceHost$rawAvatar"
            else -> rawAvatar
        }
    return GithubRepoSummary(
        id = RepoIdCodec.encode(sourceHost, id ?: stableGiteeId(fullName)),
        name = repoPath,
        fullName = fullName,
        owner =
            GithubUser(
                id = owner?.id ?: 0,
                login = ownerPath,
                avatarUrl = absoluteAvatar,
                htmlUrl =
                    owner?.htmlUrl?.takeIf { it.isNotBlank() }
                        ?: "https://$sourceHost/$ownerPath",
            ),
        description = description,
        defaultBranch = defaultBranch?.takeIf { it.isNotBlank() } ?: "main",
        htmlUrl = htmlUrl,
        stargazersCount = stargazersCount,
        forksCount = forksCount,
        language = language?.takeIf { it.isNotBlank() },
        topics = null,
        releasesUrl = "$htmlUrl/releases",
        updatedAt = updatedAt ?: pushedAt ?: "",
        pushedAt = pushedAt,
        isFork = fork ?: false,
        sourceHost = sourceHost,
        topicCodes = emptyList(),
    )
}

// Attach files live behind their own endpoint when the release payload
// embeds no assets; this folds them into the embedded asset shape so the
// release mapper has exactly one asset path to handle.
fun GiteeAttachFileNetwork.toReleaseAssetNetwork(): GiteeReleaseAssetNetwork =
    GiteeReleaseAssetNetwork(
        id = id,
        name = name,
        size = size,
        browserDownloadUrl = browserDownloadUrl,
        downloadUrl = downloadUrl ?: url,
    )

fun GiteeReleaseNetwork.toReleaseNetwork(projectWebUrl: String): ReleaseNetwork {
    val attachAssets =
        assets.mapNotNull { asset ->
            val downloadUrl =
                asset.browserDownloadUrl?.takeIf { it.isNotBlank() }
                    ?: asset.downloadUrl?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
            val assetName = asset.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AssetNetwork(
                id = asset.id ?: stableGiteeId(downloadUrl),
                name = assetName,
                contentType = asset.contentType ?: giteeContentTypeFor(assetName),
                size = asset.size ?: 0,
                downloadUrl = downloadUrl,
            )
        }
    return ReleaseNetwork(
        id = id ?: stableGiteeId("$projectWebUrl#$tagName"),
        tagName = tagName,
        name = name,
        draft = draft ?: false,
        prerelease = prerelease,
        author = null,
        publishedAt = publishedAt ?: createdAt,
        createdAt = createdAt,
        body = body,
        tarballUrl = tarballUrl ?: "",
        zipballUrl = zipballUrl ?: "",
        // The release page url shape was not verified live; the payload
        // value wins when present and the tag path is the fallback guess.
        htmlUrl =
            htmlUrl?.takeIf { it.isNotBlank() }
                ?: "$projectWebUrl/releases/tag/$tagName",
        assets = attachAssets,
    )
}

private fun giteeContentTypeFor(name: String): String? =
    if (name.endsWith(".apk", ignoreCase = true)) {
        "application/vnd.android.package-archive"
    } else {
        null
    }

fun stableGiteeId(seed: String): Long = seed.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL
