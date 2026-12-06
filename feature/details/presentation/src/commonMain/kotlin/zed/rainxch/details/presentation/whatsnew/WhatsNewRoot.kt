package zed.rainxch.details.presentation.whatsnew

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mikepenz.markdown.compose.Markdown
import io.ktor.client.HttpClient
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.markdown.MarkdownImageTransformer
import zed.rainxch.core.presentation.components.markdown.githubStoreMarkdownComponents
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownColors
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownTypography
import zed.rainxch.core.presentation.components.progress.KomiLoadingIndicator
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.details.presentation.components.LanguagePicker
import zed.rainxch.details.presentation.components.TranslationCard
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.details_whats_new_screen_title
import zed.rainxch.githubstore.core.presentation.res.translation_card_cancel
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_original
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_translation
import zed.rainxch.githubstore.core.presentation.res.translation_card_translate_to
import zed.rainxch.githubstore.core.presentation.res.translation_card_translated_by
import zed.rainxch.githubstore.core.presentation.res.translation_provider_bing
import zed.rainxch.githubstore.core.presentation.res.translation_provider_deepl
import zed.rainxch.githubstore.core.presentation.res.translation_provider_google
import zed.rainxch.githubstore.core.presentation.res.translation_provider_libre
import zed.rainxch.githubstore.core.presentation.res.translation_provider_microsoft
import zed.rainxch.githubstore.core.presentation.res.translation_provider_youdao

@Composable
fun WhatsNewRoot(
    repositoryId: Long,
    owner: String,
    repo: String,
    sourceHost: String?,
    onNavigateBack: () -> Unit,
    viewModel: DetailsWhatsNewViewModel =
        koinViewModel {
            parametersOf(repositoryId, owner, repo, sourceHost)
        },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    WhatsNewScreen(
        state = state,
        onBack = onNavigateBack,
        onTranslate = viewModel::translate,
        onToggleTranslation = viewModel::toggleTranslation,
        onPickLanguage = viewModel::showLanguagePicker,
        onDismissLanguagePicker = viewModel::dismissLanguagePicker,
        onLanguageQueryChange = viewModel::onLanguageQueryChange,
        onClearTranslation = viewModel::clearTranslation,
    )
}

@Composable
private fun WhatsNewScreen(
    state: DetailsWhatsNewState,
    onBack: () -> Unit,
    onTranslate: (Long, String) -> Unit,
    onToggleTranslation: (Long) -> Unit,
    onPickLanguage: () -> Unit,
    onDismissLanguagePicker: () -> Unit,
    onLanguageQueryChange: (String) -> Unit,
    onClearTranslation: (Long) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val probeClient = koinInject<HttpClient>(qualifier = named("test"))
    val imageTransformer = remember(probeClient) { MarkdownImageTransformer(probeClient) }
    val colors = rememberMarkdownColors()
    val typography = rememberMarkdownTypography()
    val components =
        remember(isDark, imageTransformer) {
            githubStoreMarkdownComponents(imageTransformer, isDark)
        }
    val personalityColors = LocalPersonality.current.colors
    val latestRelease = state.releases.firstOrNull()
    val effectiveTargetCode =
        latestRelease?.translation?.targetLanguageCode ?: state.deviceLanguageCode
    val effectiveTargetName =
        latestRelease?.translation?.targetLanguageDisplayName
            ?: SupportedLanguages.all.firstOrNull { it.code == effectiveTargetCode }?.displayName
            ?: effectiveTargetCode

    KomiScaffold(
        topBar = {
            KomiTopBar(
                onBack = onBack,
                title = state.repoName,
            )
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                state.isLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) { KomiLoadingIndicator() }
                }

                state.errorMessage != null -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        KomiText(
                            text = state.errorMessage,
                            role = KomiTextRole.Body,
                            color = personalityColors.error,
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        item(key = "header") {
                            KomiText(
                                text = stringResource(Res.string.details_whats_new_screen_title),
                                role = KomiTextRole.ScreenTitle,
                                color = personalityColors.onBackground,
                            )
                        }

                        if (latestRelease != null) {
                            item(key = "translation_card") {
                                TranslationCard(
                                    state = latestRelease.translation,
                                    deviceLanguageCode = state.deviceLanguageCode,
                                    onPickLanguage = onPickLanguage,
                                    onTranslate = { code -> onTranslate(latestRelease.id, code) },
                                    onToggle = { onToggleTranslation(latestRelease.id) },
                                    onCancel = { onClearTranslation(latestRelease.id) },
                                )
                            }
                        }

                        items(items = state.releases, key = { it.id }) { release ->
                            val rowShape = RoundedCornerShape(LocalPersonality.current.shape.corner)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(rowShape)
                                            .border(
                                                width = 1.dp,
                                                color = personalityColors.outline,
                                                shape = rowShape,
                                            ).background(personalityColors.surface)
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    KomiText(
                                        text = release.tagName,
                                        role = KomiTextRole.CardTitle,
                                        color = personalityColors.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )

                                    KomiText(
                                        text = release.publishedDate,
                                        role = KomiTextRole.Caption,
                                        color = personalityColors.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }

                                if (release.id != latestRelease?.id) {
                                    ReleaseTranslateAction(
                                        translation = release.translation,
                                        targetLanguageDisplayName = effectiveTargetName,
                                        onTranslate = { onTranslate(release.id, effectiveTargetCode) },
                                        onToggle = { onToggleTranslation(release.id) },
                                        onCancel = { onClearTranslation(release.id) },
                                    )
                                }

                                Spacer(Modifier.height(6.dp))

                                Markdown(
                                    content = release.body,
                                    colors = colors,
                                    typography = typography,
                                    imageTransformer = imageTransformer,
                                    components = components,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    LanguagePicker(
        isVisible = state.isLanguagePickerVisible,
        query = state.languagePickerQuery,
        languages = state.filteredLanguages,
        selectedLanguageCode = effectiveTargetCode,
        deviceLanguageCode = state.deviceLanguageCode,
        onQueryChange = onLanguageQueryChange,
        onLanguageSelected = { lang ->
            onDismissLanguagePicker()
            latestRelease?.id?.let { onTranslate(it, lang.code) }
        },
        onDismiss = onDismissLanguagePicker,
    )
}

@Composable
private fun ReleaseTranslateAction(
    translation: TranslationState,
    targetLanguageDisplayName: String,
    onTranslate: () -> Unit,
    onToggle: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            translation.isTranslating -> {
                KomiButton(
                    onClick = onCancel,
                    label = stringResource(Res.string.translation_card_cancel),
                    variant = KomiButtonVariant.Outline,
                    loading = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            translation.translatedText != null -> {
                KomiButton(
                    onClick = onToggle,
                    label =
                        if (translation.isShowingTranslation) {
                            stringResource(Res.string.translation_card_show_original)
                        } else {
                            stringResource(Res.string.translation_card_show_translation)
                        },
                    variant = KomiButtonVariant.Outline,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            else -> {
                KomiButton(
                    onClick = onTranslate,
                    label =
                        stringResource(
                            Res.string.translation_card_translate_to,
                            targetLanguageDisplayName,
                        ),
                    variant = KomiButtonVariant.Primary,
                    leadingIcon = Icons.Outlined.Translate,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (translation.error != null) {
            KomiText(
                text = translation.error,
                role = KomiTextRole.Body,
                color = colors.error,
            )
        }

        if (translation.translatedText != null && translation.provider != null) {
            KomiText(
                text =
                    stringResource(
                        Res.string.translation_card_translated_by,
                        providerLabel(translation.provider),
                    ),
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun providerLabel(provider: TranslationProvider): String =
    when (provider) {
        TranslationProvider.BING -> stringResource(Res.string.translation_provider_bing)
        TranslationProvider.GOOGLE -> stringResource(Res.string.translation_provider_google)
        TranslationProvider.YOUDAO -> stringResource(Res.string.translation_provider_youdao)
        TranslationProvider.LIBRE_TRANSLATE -> stringResource(Res.string.translation_provider_libre)
        TranslationProvider.DEEPL -> stringResource(Res.string.translation_provider_deepl)
        TranslationProvider.MICROSOFT -> stringResource(Res.string.translation_provider_microsoft)
    }
