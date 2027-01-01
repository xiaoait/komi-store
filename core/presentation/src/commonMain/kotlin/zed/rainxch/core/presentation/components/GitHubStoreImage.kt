package zed.rainxch.core.presentation.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.compose.rememberConstraintsSizeResolver
import coil3.request.ImageRequest
import zed.rainxch.core.presentation.locals.LocalPersonality
import kotlin.math.abs

// Forge search indexes often carry no owner avatar (AtomGit and GitLab rows
// arrive with a blank avatarUrl). A blank or unloadable avatar used to reach
// the image loader and render the warning triangle, which reads as an error
// on every such card and detail header. Blank and error now render a letter
// avatar instead: owner initial on a deterministic personality color.
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun GitHubStoreImage(
    imageModel: () -> Any?,
    modifier: Modifier = Modifier,
    colorFilter: ColorFilter? = null,
    showLoadingIndicator: Boolean = true,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = null,
    fallbackLabel: String? = null,
) {
    val model = imageModel()
    if (model == null || (model is String && model.isBlank())) {
        LetterAvatar(label = fallbackLabel, modifier = modifier)
        return
    }

    val sizeResolver = rememberConstraintsSizeResolver()
    val platformContext = LocalPlatformContext.current
    val request =
        remember(model, sizeResolver) {
            ImageRequest
                .Builder(platformContext)
                .data(model)
                .size(sizeResolver)
                .build()
        }
    val painter = rememberAsyncImagePainter(model = request)
    val state by painter.state.collectAsState()
    val resolvedModifier = modifier.then(sizeResolver)

    when (state) {
        is AsyncImagePainter.State.Success -> {
            Image(
                painter = painter,
                contentDescription = contentDescription,
                modifier = resolvedModifier,
                contentScale = contentScale,
                colorFilter = colorFilter,
            )
        }

        is AsyncImagePainter.State.Error -> {
            LetterAvatar(label = fallbackLabel, modifier = resolvedModifier)
        }

        is AsyncImagePainter.State.Loading -> {
            Box(modifier = resolvedModifier, contentAlignment = Alignment.Center) {
                if (showLoadingIndicator) CircularWavyProgressIndicator()
            }
        }

        is AsyncImagePainter.State.Empty -> {
            LetterAvatar(label = fallbackLabel, modifier = resolvedModifier)
        }
    }
}

@Composable
private fun LetterAvatar(
    label: String?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val name = label?.trim().orEmpty()
    val initial =
        name
            .firstOrNull { it.isLetterOrDigit() }
            ?.uppercaseChar()
            ?.toString()
            ?: "?"
    val backgrounds =
        listOf(
            colors.primaryContainer,
            colors.surfaceVariant,
            colors.primaryTint,
            colors.errorTint,
        )
    val foregrounds =
        listOf(
            colors.onPrimaryContainer,
            colors.onSurfaceVariant,
            colors.primary,
            colors.error,
        )
    val index = abs(name.hashCode()) % backgrounds.size
    Box(
        modifier = modifier.background(backgrounds[index]),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = foregrounds[index],
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp,
        )
    }
}
