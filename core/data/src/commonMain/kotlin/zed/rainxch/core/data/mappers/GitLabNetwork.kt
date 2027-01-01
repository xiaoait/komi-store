package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.AssetNetwork
import zed.rainxch.core.data.dto.GitLabProjectNetwork
import zed.rainxch.core.data.dto.GitLabReleaseNetwork
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.utils.RepoIdCodec

fun GitLabProjectNetwork.toSummary(sourceHost: String): GithubRepoSummary {
    val ownerPath = pathWithNamespace.substringBeforeLast('/', "")
    // GitLab returns uploaded avatars as host-relative paths; the image loader
    // needs an absolute URL or the card falls back to the warning placeholder.
    val rawAvatar =
        namespace?.avatarUrl?.takeIf { it.isNotBlank() }
            ?: avatarUrl?.takeIf { it.isNotBlank() }
    val absoluteAvatar =
        when {
            rawAvatar == null -> ""
            rawAvatar.startsWith("/") -> "https://$sourceHost$rawAvatar"
            else -> rawAvatar
        }
    return GithubRepoSummary(
        id = RepoIdCodec.encode(sourceHost, id),
        // Name must be the path segment, not the display name: detail lookup
        // queries owner/name, and display names differ from paths (the
        // F-Droid client displays as Client but lives at fdroidclient).
        name = pathWithNamespace.substringAfterLast('/'),
        fullName = pathWithNamespace,
        owner =
            GithubUser(
                id = namespace?.id ?: 0,
                login = ownerPath,
                avatarUrl = absoluteAvatar,
                htmlUrl = "https://$sourceHost/$ownerPath",
            ),
        description = description,
        defaultBranch = defaultBranch ?: "main",
        htmlUrl = webUrl,
        stargazersCount = starCount,
        forksCount = forksCount,
        language = null,
        topics = tagList.ifEmpty { null },
        releasesUrl = "$webUrl/-/releases",
        updatedAt = lastActivityAt ?: "",
        isFork = forkedFromProject != null,
        sourceHost = sourceHost,
        topicCodes = tagList.map { it.lowercase() },
    )
}

// GitLab has no GitHub-style assets array. A release's files come from two places:
// the maintainer's Release Links (assets.links) and plain uploads whose only trace
// is a /uploads/<hash>/<file> Markdown link in the release description. Both are
// synthesized into AssetNetwork entries here so the rest of the app reads GitLab
// releases exactly like GitHub ones.
fun GitLabReleaseNetwork.toReleaseNetwork(projectWebUrl: String): ReleaseNetwork {
    val linkAssets =
        assets?.links.orEmpty().mapNotNull { link ->
            if (link.name.isBlank()) return@mapNotNull null
            val downloadUrl = link.directAssetUrl ?: link.url ?: return@mapNotNull null
            AssetNetwork(
                id = link.id,
                name = link.name,
                contentType = contentTypeFor(link.name),
                size = 0,
                downloadUrl = downloadUrl,
            )
        }
    val uploadAssets = description?.let { extractUploadAssets(it, projectWebUrl) }.orEmpty()
    val sources = assets?.sources.orEmpty()
    return ReleaseNetwork(
        id = stableReleaseId(projectWebUrl, tagName),
        tagName = tagName,
        name = name,
        draft = false,
        prerelease = false,
        author = null,
        publishedAt = releasedAt,
        createdAt = createdAt,
        body = description,
        tarballUrl = sources.firstOrNull { it.format == "tar.gz" }?.url ?: "",
        zipballUrl = sources.firstOrNull { it.format == "zip" }?.url ?: "",
        htmlUrl = links?.self ?: "$projectWebUrl/-/releases/$tagName",
        assets = linkAssets + uploadAssets,
    )
}

private fun contentTypeFor(name: String): String? =
    if (name.endsWith(".apk", ignoreCase = true)) {
        "application/vnd.android.package-archive"
    } else {
        null
    }

private fun extractUploadAssets(
    markdown: String,
    projectWebUrl: String,
): List<AssetNetwork> =
    UPLOAD_LINK_REGEX
        .findAll(markdown.take(MAX_MARKDOWN_LENGTH))
        .map { match ->
            val hex = match.groupValues[1]
            val file = match.groupValues[2]
            val downloadUrl = "$projectWebUrl/uploads/$hex/$file"
            AssetNetwork(
                id = stableAssetId(downloadUrl),
                name = file,
                contentType = contentTypeFor(file),
                size = 0,
                downloadUrl = downloadUrl,
            )
        }.toList()

// GitLab releases and bare uploads carry no numeric ids, so stable hashes of the
// download URL and the release tag stand in. The update checker keys on tag and
// asset name, so a hash collision here is harmless.
private fun stableAssetId(downloadUrl: String): Long = downloadUrl.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL

private fun stableReleaseId(
    projectWebUrl: String,
    tagName: String,
): Long = "$projectWebUrl@$tagName".hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL

private const val MAX_MARKDOWN_LENGTH = 20_000

private val UPLOAD_LINK_REGEX =
    Regex("""\[[^\]]*]\(/uploads/([0-9a-fA-F]{32})/([^)\s]+)\)""")
