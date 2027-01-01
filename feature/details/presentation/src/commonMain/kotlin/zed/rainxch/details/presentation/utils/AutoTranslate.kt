package zed.rainxch.details.presentation.utils

import zed.rainxch.details.domain.util.isChineseDominantText
import zed.rainxch.details.presentation.model.TranslationState

// Normalize region tags to the base language providers expect, so
// zh-Hans, zh-CN and zh all resolve to zh and never leak a variant a
// provider reads as a different target.
internal fun normalizeLanguageTag(tag: String?): String? {
    val trimmed = tag?.trim()?.lowercase()?.replace('_', '-') ?: return null
    if (trimmed.isEmpty()) return null
    return trimmed.substringBefore('-')
}

internal fun autoTranslateTargetLanguage(
    explicitTarget: String?,
    appLanguage: String?,
    deviceLanguage: String?,
): String? =
    sequenceOf(explicitTarget, appLanguage, deviceLanguage)
        .mapNotNull { normalizeLanguageTag(it) }
        .firstOrNull { it.isNotEmpty() }

internal fun shouldAutoTranslate(
    text: String?,
    targetLanguage: String?,
    sourceLanguage: String?,
    alreadyTranslated: Boolean,
): Boolean {
    val target = targetLanguage?.trim().orEmpty()
    val source = sourceLanguage?.trim().orEmpty()
    val changesLanguage =
        target.isNotEmpty() && (source.isEmpty() || !source.equals(target, ignoreCase = true))
    return !alreadyTranslated && !text.isNullOrBlank() && changesLanguage
}

// Description auto-translate is state driven, not load order driven. A
// load branch can reset the translation state after an early trigger, or
// a trigger can fire before the repository lands, so the decision is
// re-evaluated whenever the repository or translation state changes and
// retries a bounded number of times per repository and text.
internal fun shouldRetryDescriptionTranslation(
    description: String?,
    isTranslating: Boolean,
    translatedText: String?,
    attempts: Int,
    maxAttempts: Int = 3,
): Boolean =
    !description.isNullOrBlank() &&
        !isTranslating &&
        translatedText == null &&
        attempts < maxAttempts

internal fun isChineseDominantDescription(text: String?): Boolean = isChineseDominantText(text)

// Single chip derivation from the original text and the translation
// state. Header visibility and label both read this, so a Chinese
// dominant description can never show a translating or translate
// chip and the label always matches the rendered text.
enum class DescriptionChip {
    HIDDEN,
    TRANSLATING,
    SHOW_ORIGINAL,
    TRANSLATE,
}

internal fun descriptionChip(
    originalDescription: String?,
    translation: TranslationState,
    deviceLanguageCode: String,
): DescriptionChip {
    if (originalDescription.isNullOrBlank()) return DescriptionChip.HIDDEN
    val chineseTarget =
        deviceLanguageCode.startsWith("zh", ignoreCase = true) ||
            translation.targetLanguageCode?.startsWith("zh", ignoreCase = true) == true
    if (chineseTarget && isChineseDominantText(originalDescription)) {
        return DescriptionChip.HIDDEN
    }
    return when {
        translation.isTranslating -> {
            DescriptionChip.TRANSLATING
        }

        translation.isShowingTranslation && translation.translatedText != null -> {
            DescriptionChip.SHOW_ORIGINAL
        }

        else -> {
            DescriptionChip.TRANSLATE
        }
    }
}

// The header description decision is made before any translating state
// is entered. A Chinese dominant description with a Chinese target
// never starts a job, so the mini chip cannot sit on translating for
// text the user already reads; mixed text that is not Chinese
// dominant still translates.
internal fun shouldAutoTranslateDescription(
    description: String?,
    targetLanguage: String?,
    alreadyTranslated: Boolean,
): Boolean {
    if (!shouldAutoTranslate(description, targetLanguage, null, alreadyTranslated)) return false
    val target = normalizeLanguageTag(targetLanguage)
    return !(target == "zh" && isChineseDominantDescription(description))
}
