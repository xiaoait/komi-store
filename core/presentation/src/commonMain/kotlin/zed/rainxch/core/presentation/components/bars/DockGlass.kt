package zed.rainxch.core.presentation.components.bars

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import zed.rainxch.core.domain.model.appearance.DockGlassSettings
import zed.rainxch.core.domain.model.appearance.DockGlassStyle
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.model.PersonalityColors

// One formula for the real dock and the settings preview, so the preview
// cannot drift from what the dock actually draws.
internal data class DockGlassSpec(
    val shape: Shape,
    val tint: Color,
    val borderColor: Color,
    val borderWidth: Dp,
    val highlight: Color,
    val shadowElevation: Dp,
)

internal fun dockGlassSpec(
    settings: DockGlassSettings,
    colors: PersonalityColors,
): DockGlassSpec {
    val alpha = (1f - settings.transparency.coerceIn(0f, 1f)) * 0.85f + 0.08f
    val outline = settings.style == DockGlassStyle.OUTLINE
    return DockGlassSpec(
        shape =
            when (settings.style) {
                DockGlassStyle.FULL_WIDTH -> RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
                DockGlassStyle.OUTLINE -> RoundedCornerShape(24.dp)
                else -> RoundedCornerShape(36.dp)
            },
        tint = colors.surfaceContainerHigh.copy(alpha = if (outline) alpha * 0.35f else alpha),
        borderColor = colors.onSurface.copy(alpha = if (outline) 0.45f else 0.22f),
        borderWidth = if (outline) 1.5.dp else 1.dp,
        highlight = Color.White.copy(alpha = if (colors.isDark) 0.28f else 0.55f),
        shadowElevation = if (outline) 0.dp else 10.dp,
    )
}

// The content under the dock, recorded by the scaffold so the glass can
// draw it blurred. Only recorded while a glass style is on.
@Stable
internal class DockBackdrop {
    var layer: GraphicsLayer? = null

    // Plain var, read in the draw phase only. As snapshot state it recomposed
    // the whole card on every frame of a tab slide, which stalled the switch.
    var origin: Offset = Offset.Zero
}

// Applied to the layer behind the dock content: the recorded backdrop
// drawn aligned and blurred, then tint and top highlight over it.
internal fun Modifier.dockGlassBackground(
    spec: DockGlassSpec,
    backdrop: DockBackdrop?,
    cardOrigin: () -> Offset,
    blurRadiusPx: Float,
): Modifier {
    val layer = backdrop?.layer
    return this
        .clip(spec.shape)
        .then(
            if (layer != null && blurRadiusPx > 0f) {
                Modifier
                    .graphicsLayer {
                        clip = true
                        shape = spec.shape
                        renderEffect = BlurEffect(blurRadiusPx, blurRadiusPx, TileMode.Clamp)
                    }.drawBehind {
                        // Origins are read here, in the draw phase, so a moving
                        // card never recomposes just to track its position.
                        val offset = cardOrigin() - backdrop.origin
                        drawContext.canvas.save()
                        drawContext.canvas.translate(-offset.x, -offset.y)
                        drawLayer(layer)
                        drawContext.canvas.restore()
                    }
            } else {
                Modifier
            },
        ).drawBehind {
            drawRect(spec.tint)
            drawRect(
                brush =
                    Brush.verticalGradient(
                        colors = listOf(spec.highlight, Color.Transparent),
                        startY = 0f,
                        endY = size.height * 0.55f,
                    ),
            )
        }.border(spec.borderWidth, spec.borderColor, spec.shape)
}

@Composable
fun Modifier.trackDockOrigin(onOrigin: (Offset) -> Unit): Modifier = onGloballyPositioned { onOrigin(it.positionInRoot()) }

// Settings preview: a miniature dock drawn with the same spec as the real one.
@Composable
fun DockGlassPreview(
    settings: DockGlassSettings,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val spec = dockGlassSpec(settings, colors)
    val icons = listOf(Icons.Filled.Home, Icons.Filled.Leaderboard, Icons.Filled.Search, Icons.Filled.Person)
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(64.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(colors.primary.copy(alpha = 0.35f), colors.surfaceVariant),
                    ),
                    RoundedCornerShape(16.dp),
                ).padding(horizontal = if (settings.style == DockGlassStyle.FULL_WIDTH) 0.dp else 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .clip(spec.shape)
                    .background(spec.tint)
                    .border(spec.borderWidth, spec.borderColor, spec.shape)
                    .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icons.forEachIndexed { index, icon ->
                val selected = index == icons.lastIndex
                Box(
                    modifier =
                        if (selected) {
                            Modifier
                                .background(
                                    if (settings.style == DockGlassStyle.SLIDER) {
                                        Brush.verticalGradient(listOf(spec.highlight, colors.onSurface.copy(alpha = 0.14f)))
                                    } else {
                                        Brush.verticalGradient(
                                            listOf(colors.onSurface.copy(alpha = 0.16f), colors.onSurface.copy(alpha = 0.16f)),
                                        )
                                    },
                                    CircleShape,
                                ).padding(horizontal = 14.dp, vertical = 5.dp)
                        } else {
                            Modifier.padding(horizontal = 14.dp, vertical = 5.dp)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint =
                            if (selected) {
                                colors.onSurface
                            } else {
                                colors.onSurfaceVariant
                            },
                    )
                }
            }
        }
    }
}
