package zed.rainxch.details.presentation.model

data class WhatsNewReleaseUi(
    val id: Long,
    val tagName: String,
    val publishedDate: String,
    val body: String,
    val translation: TranslationState = TranslationState(),
)
