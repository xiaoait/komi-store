package zed.rainxch.details.domain.util

// Single Han dominance rule for every translation surface. Chinese
// sentences carry English tech terms (Android, TV, Kotlin, CMS), so
// Han over half of all letters missed real Chinese descriptions at
// 48 percent Han and sent them into translation with a stuck chip.
// Han at 40 percent of letters with at least 4 Han characters reads
// as Chinese; mostly English text with a few Han characters still
// translates.
fun isChineseDominantText(text: String?): Boolean {
    if (text.isNullOrBlank()) return false
    val stripped =
        text
            .replace(Regex("(?s)```.*?```"), " ")
            .replace(Regex("`[^`]*`"), " ")
            .replace(Regex("https?://\\S+"), " ")
    var han = 0
    var letters = 0
    for (ch in stripped) {
        if (!ch.isLetter()) continue
        letters++
        if (ch in '\u3400'..'\u4DBF' || ch in '\u4E00'..'\u9FFF' || ch in '\uF900'..'\uFAFF') {
            han++
        }
    }
    return han >= 4 && han * 5 >= letters * 2
}
