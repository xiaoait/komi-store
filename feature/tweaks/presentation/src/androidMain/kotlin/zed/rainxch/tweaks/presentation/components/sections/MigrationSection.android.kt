package zed.rainxch.tweaks.presentation.components.sections

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.migrate_export
import zed.rainxch.githubstore.core.presentation.res.migrate_import
import zed.rainxch.tweaks.presentation.TweaksAction
import zed.rainxch.tweaks.presentation.components.shell.SettingsDrillRow
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup

@Composable
actual fun MigrationSectionContent(
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier,
) {
    val exportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip"),
        ) { uri ->
            if (uri != null) {
                onAction(TweaksAction.OnMigrateExportTarget(uri.toString()))
            }
        }
    val importLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                onAction(TweaksAction.OnMigrateImportSource(uri.toString()))
            }
        }

    SettingsGroup(modifier = modifier) {
        SettingsDrillRow(
            title = stringResource(Res.string.migrate_export),
            onClick = { exportLauncher.launch("komi-migrate.zip") },
        )
        SettingsDrillRow(
            title = stringResource(Res.string.migrate_import),
            onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
            last = true,
        )
    }
}
