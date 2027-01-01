package zed.rainxch.core.domain.model.appearance

enum class DockGlassStyle {
    OFF,
    CAPSULE,
    FULL_WIDTH,
    SLIDER,
    OUTLINE,
    ;

    companion object {
        fun fromName(name: String?): DockGlassStyle =
            // Refraction was removed in .73; users who picked it fall back
            // to the floating capsule instead of the original dock.
            if (name == "REFRACTION") CAPSULE else entries.find { it.name == name } ?: OFF
    }
}

// Liquid glass bottom dock: style plus how see-through and how blurred
// the glass is, each 0..1. OFF is the original dock, untouched.
data class DockGlassSettings(
    val style: DockGlassStyle = DockGlassStyle.OFF,
    val transparency: Float = DEFAULT_TRANSPARENCY,
    val blur: Float = DEFAULT_BLUR,
) {
    companion object {
        const val DEFAULT_TRANSPARENCY = 0.45f
        const val DEFAULT_BLUR = 0.5f
    }
}
