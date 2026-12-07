package zed.rainxch.tweaks.presentation.components.appearance

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.inputs.KomiTextField
import zed.rainxch.core.presentation.components.overlays.KomiDialog
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.classic.classicSeedScheme
import zed.rainxch.core.presentation.personality.classic.normalizeHexColor
import zed.rainxch.core.presentation.personality.classic.parseHexColor
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cancel
import zed.rainxch.githubstore.core.presentation.res.done
import zed.rainxch.githubstore.core.presentation.res.tweaks_custom_accent_hex
import zed.rainxch.githubstore.core.presentation.res.tweaks_custom_accent_invalid_hex
import zed.rainxch.githubstore.core.presentation.res.tweaks_custom_accent_title
import zed.rainxch.tweaks.presentation.TweaksAction
import kotlin.math.roundToInt

@Composable
fun CustomAccentDialog(
    initialHex: String,
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val startHsv =
        remember(initialHex) {
            (parseHexColor(initialHex) ?: Color(0xFF3B5BDB)).toHsvArray()
        }
    var hue by remember { mutableFloatStateOf(startHsv[0]) }
    var saturation by remember { mutableFloatStateOf(startHsv[1]) }
    var value by remember { mutableFloatStateOf(startHsv[2]) }
    var hexDraft by remember { mutableStateOf(normalizeHexColor(initialHex) ?: "#3B5BDB") }
    val color = Color.hsv(hue, saturation, value)
    val hexInvalid = normalizeHexColor(hexDraft) == null

    KomiDialog(
        onDismissRequest = { onAction(TweaksAction.OnCustomAccentDialogDismiss) },
        modifier = modifier,
        title = { KomiText(stringResource(Res.string.tweaks_custom_accent_title), role = KomiTextRole.CardTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SaturationValueArea(
                    hue = hue,
                    saturation = saturation,
                    value = value,
                    onPick = { newSaturation, newValue ->
                        saturation = newSaturation
                        value = newValue
                        hexDraft = Color.hsv(hue, newSaturation, newValue).toHex()
                    },
                )
                HueBar(
                    hue = hue,
                    onPick = { newHue ->
                        hue = newHue
                        hexDraft = Color.hsv(newHue, saturation, value).toHex()
                    },
                )
                KomiTextField(
                    value = hexDraft,
                    onValueChange = { typed ->
                        hexDraft = typed
                        parseHexColor(typed)?.let { typedColor ->
                            val hsv = typedColor.toHsvArray()
                            hue = hsv[0]
                            saturation = hsv[1]
                            value = hsv[2]
                        }
                    },
                    label = stringResource(Res.string.tweaks_custom_accent_hex),
                    placeholder = "#3B5BDB",
                    error = if (hexInvalid) stringResource(Res.string.tweaks_custom_accent_invalid_hex) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                val scheme = classicSeedScheme(color, colors.isDark)
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(LocalPersonality.current.shape.cornerSmall))
                            .background(scheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    KomiText(
                        text = color.toHex(),
                        role = KomiTextRole.CardTitle,
                        color = scheme.onPrimary,
                    )
                }
            }
        },
        confirmButton = {
            KomiButton(
                onClick = { onAction(TweaksAction.OnCustomAccentConfirmed(color.toHex())) },
                label = stringResource(Res.string.done),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
            )
        },
        dismissButton = {
            KomiButton(
                onClick = { onAction(TweaksAction.OnCustomAccentDialogDismiss) },
                label = stringResource(Res.string.cancel),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
            )
        },
    )
}

@Composable
private fun SaturationValueArea(
    hue: Float,
    saturation: Float,
    value: Float,
    onPick: (Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hueColor = Color.hsv(hue, 1f, 1f)
    Canvas(
        modifier =
            modifier
                .fillMaxWidth()
                .height(200.dp)
                .clip(RoundedCornerShape(12.dp))
                .pointerInput(hue) {
                    detectTapGestures { offset ->
                        onPick(
                            (offset.x / size.width).coerceIn(0f, 1f),
                            (1f - offset.y / size.height).coerceIn(0f, 1f),
                        )
                    }
                }.pointerInput(hue) {
                    detectDragGestures { change, _ ->
                        onPick(
                            (change.position.x / size.width).coerceIn(0f, 1f),
                            (1f - change.position.y / size.height).coerceIn(0f, 1f),
                        )
                    }
                },
        onDraw = {
            drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            val thumb = Offset(saturation * size.width, (1f - value) * size.height)
            drawCircle(color = Color.White, radius = 11.dp.toPx(), center = thumb, style = Stroke(width = 2.dp.toPx()))
            drawCircle(color = Color.Black.copy(alpha = 0.25f), radius = 13.dp.toPx(), center = thumb, style = Stroke(width = 1.dp.toPx()))
        },
    )
}

@Composable
private fun HueBar(
    hue: Float,
    onPick: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rainbow =
        listOf(
            Color.Red,
            Color.Yellow,
            Color.Green,
            Color.Cyan,
            Color.Blue,
            Color.Magenta,
            Color.Red,
        )
    Canvas(
        modifier =
            modifier
                .fillMaxWidth()
                .height(28.dp)
                .clip(RoundedCornerShape(14.dp))
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        onPick((offset.x / size.width).coerceIn(0f, 1f) * 360f)
                    }
                }.pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        onPick((change.position.x / size.width).coerceIn(0f, 1f) * 360f)
                    }
                },
        onDraw = {
            drawRect(Brush.horizontalGradient(rainbow))
            val x = hue / 360f * size.width
            drawLine(
                color = Color.White,
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 3.dp.toPx(),
            )
            drawLine(
                color = Color.Black.copy(alpha = 0.25f),
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 5.dp.toPx(),
            )
        },
    )
}

private fun Color.toHsvArray(): FloatArray {
    val max = maxOf(red, green, blue)
    val min = minOf(red, green, blue)
    val delta = max - min
    val hue =
        when {
            delta == 0f -> 0f
            max == red -> 60f * ((green - blue) / delta % 6f)
            max == green -> 60f * ((blue - red) / delta + 2f)
            else -> 60f * ((red - green) / delta + 4f)
        }.let { if (it < 0f) it + 360f else it }
    val saturation = if (max == 0f) 0f else delta / max
    return floatArrayOf(hue, saturation, max)
}

private fun Color.toHex(): String {
    fun part(value: Float): String =
        (value * 255)
            .roundToInt()
            .coerceIn(0, 255)
            .toString(16)
            .uppercase()
            .padStart(2, '0')
    return "#${part(red)}${part(green)}${part(blue)}"
}
