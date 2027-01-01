package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import zed.rainxch.tweaks.presentation.TweaksAction

@Composable
actual fun MigrationSectionContent(
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier,
) {
    // Nothing to migrate on desktop; see the common declaration.
}
