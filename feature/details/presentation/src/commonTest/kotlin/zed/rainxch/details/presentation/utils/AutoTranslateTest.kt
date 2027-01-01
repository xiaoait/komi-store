package zed.rainxch.details.presentation.utils

import zed.rainxch.details.presentation.model.TranslationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoTranslateTest {
    @Test
    fun the_explicit_target_wins_over_the_app_and_device_languages() {
        assertEquals(
            "fr",
            autoTranslateTargetLanguage(
                explicitTarget = "fr",
                appLanguage = "de",
                deviceLanguage = "en",
            ),
        )
    }

    @Test
    fun a_blank_setting_falls_through_to_the_next_language() {
        assertEquals(
            "de",
            autoTranslateTargetLanguage(
                explicitTarget = " ",
                appLanguage = "de",
                deviceLanguage = "en",
            ),
        )
        assertEquals(
            "en",
            autoTranslateTargetLanguage(
                explicitTarget = null,
                appLanguage = "",
                deviceLanguage = "en",
            ),
        )
        assertNull(
            autoTranslateTargetLanguage(
                explicitTarget = null,
                appLanguage = null,
                deviceLanguage = "",
            ),
        )
    }

    @Test
    fun region_tags_normalize_to_the_base_language() {
        assertEquals("zh", autoTranslateTargetLanguage("zh-Hans", "en", "en"))
        assertEquals("zh", autoTranslateTargetLanguage(null, "zh-CN", "en"))
        assertEquals("zh", autoTranslateTargetLanguage(null, null, "zh"))
        assertEquals("en", autoTranslateTargetLanguage("en-US", "zh", "zh"))
        assertEquals("zh", normalizeLanguageTag("ZH_hans"))
        assertNull(normalizeLanguageTag(" "))
    }

    @Test
    fun only_content_that_changes_language_is_translated() {
        assertTrue(shouldAutoTranslate("hello", "de", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate("hello", "en", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate("hello", "EN", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate(" ", "de", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate(null, "de", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate("hello", " ", "en", alreadyTranslated = false))
        assertFalse(shouldAutoTranslate("hello", "de", "en", alreadyTranslated = true))
        assertTrue(shouldAutoTranslate("hello", "de", null, alreadyTranslated = false))
    }

    @Test
    fun description_translation_retries_after_a_state_reset_but_is_bounded() {
        // Repository landed, no translation yet: trigger.
        assertTrue(
            shouldRetryDescriptionTranslation("hello", isTranslating = false, translatedText = null, attempts = 0),
        )
        // A load branch reset the finished translation: trigger again.
        assertTrue(
            shouldRetryDescriptionTranslation("hello", isTranslating = false, translatedText = null, attempts = 1),
        )
        // In flight or already translated (including same language skip
        // returning the original): do not trigger.
        assertFalse(
            shouldRetryDescriptionTranslation("hello", isTranslating = true, translatedText = null, attempts = 1),
        )
        assertFalse(
            shouldRetryDescriptionTranslation("hello", isTranslating = false, translatedText = "hallo", attempts = 1),
        )
        assertFalse(
            shouldRetryDescriptionTranslation("hello", isTranslating = false, translatedText = "hello", attempts = 1),
        )
        // Repeated failures stop instead of looping forever.
        assertFalse(
            shouldRetryDescriptionTranslation("hello", isTranslating = false, translatedText = null, attempts = 3),
        )
        assertFalse(
            shouldRetryDescriptionTranslation(" ", isTranslating = false, translatedText = null, attempts = 0),
        )
        assertFalse(
            shouldRetryDescriptionTranslation(null, isTranslating = false, translatedText = null, attempts = 0),
        )
    }

    @Test
    fun chip_derivation_hides_chinese_dominant_and_matches_rendered_text() {
        val hongguotv =
            "非官方红果短剧 Android 客户端，支持 Android 手机、Android TV 和电视盒子。" +
                "Kotlin + Media3 / ExoPlayer，提供短剧浏览、在线播放、第三方 CMS 片源及双播放器无缝接续。"
        // Chinese sentence with English tech terms: no chip at all,
        // even while a stale translating flag is set.
        assertEquals(
            DescriptionChip.HIDDEN,
            descriptionChip(
                hongguotv,
                TranslationState(isTranslating = true),
                "zh",
            ),
        )
        assertEquals(
            DescriptionChip.TRANSLATING,
            descriptionChip("English client", TranslationState(isTranslating = true), "zh"),
        )
        assertEquals(
            DescriptionChip.SHOW_ORIGINAL,
            descriptionChip(
                "English client",
                TranslationState(translatedText = "英文客户端", isShowingTranslation = true),
                "zh",
            ),
        )
        assertEquals(
            DescriptionChip.TRANSLATE,
            descriptionChip("English client", TranslationState(), "zh"),
        )
        assertEquals(
            DescriptionChip.HIDDEN,
            descriptionChip(" ", TranslationState(), "zh"),
        )
    }

    @Test
    fun chinese_dominant_description_never_enters_auto_translation_for_chinese_target() {
        assertFalse(
            shouldAutoTranslateDescription(
                "这是一个红果短剧安卓客户端项目",
                "zh-Hans",
                alreadyTranslated = false,
            ),
        )
        assertTrue(
            shouldAutoTranslateDescription(
                "Unofficial Hongguo short drama Android client",
                "zh",
                alreadyTranslated = false,
            ),
        )
        assertTrue(
            shouldAutoTranslateDescription(
                "这是一个红果短剧安卓客户端项目",
                "en",
                alreadyTranslated = false,
            ),
        )
        assertFalse(
            shouldAutoTranslateDescription("hello", "zh", alreadyTranslated = true),
        )
    }

    @Test
    fun chinese_dominant_descriptions_hide_the_manual_button() {
        assertTrue(isChineseDominantDescription("这是一个红果短剧安卓客户端项目"))
        assertFalse(isChineseDominantDescription("Unofficial Hongguo short drama Android client"))
        assertFalse(isChineseDominantDescription(null))
        assertFalse(isChineseDominantDescription("红果"))
        assertFalse(
            isChineseDominantDescription(
                "红果短剧 Android TV app for Hongguo short dramas on Windows and Linux",
            ),
        )
    }
}
