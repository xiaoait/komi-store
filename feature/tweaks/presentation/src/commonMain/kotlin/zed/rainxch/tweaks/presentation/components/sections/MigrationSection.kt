package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import zed.rainxch.tweaks.presentation.TweaksAction

// Export and import rows for moving app data between installs with
// different package names. Android-only: desktop data survives reinstalls,
// so the desktop actual renders nothing.
@Composable
expect fun MigrationSectionContent(
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier = Modifier,
)
