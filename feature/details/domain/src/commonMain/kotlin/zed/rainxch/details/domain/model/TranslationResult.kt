package zed.rainxch.details.domain.model

import zed.rainxch.core.domain.model.settings.TranslationProvider

data class TranslationResult(
    val translatedText: String,
    val detectedSourceLanguage: String?,
    val provider: TranslationProvider?,
)
