package zed.rainxch.core.domain.model.appearance

enum class AccentId {
    MONO,
    CRIMSON,
    COBALT,
    SUN,
    FROST,

    // Classic on Android 12+ only: the system's colors from the wallpaper.
    WALLPAPER,

    // Classic only: the seed is the saved custom hex, not a fixed color.
    CUSTOM,
    ;

    companion object {
        fun fromName(name: String?): AccentId = entries.firstOrNull { it.name == name } ?: CRIMSON
    }
}

// The seed used until the user picks a custom color.
const val DEFAULT_CUSTOM_ACCENT_HEX = "#3B5BDB"
