package zed.rainxch.details.presentation.model

import androidx.compose.runtime.Immutable
import zed.rainxch.core.domain.model.settings.TranslationProvider

@Immutable
data class TranslationState(
    val isTranslating: Boolean = false,
    val translatedText: String? = null,
    val isShowingTranslation: Boolean = false,
    val targetLanguageCode: String? = null,
    val targetLanguageDisplayName: String? = null,
    val detectedSourceLanguage: String? = null,
    val provider: TranslationProvider? = null,
    val error: String? = null,
)
