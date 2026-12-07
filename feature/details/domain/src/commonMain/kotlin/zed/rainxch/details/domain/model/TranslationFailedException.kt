package zed.rainxch.details.domain.model

class TranslationFailedException(
    val reason: String,
) : RuntimeException(reason)
