package zed.rainxch.details.data.repository

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslationValidationTest {
    @Test
    fun poisonedEnglishResultForChineseTargetIsRejected() {
        assertFalse(
            isValidTranslation("Red Fruit TV Edition", "Red Fruit TV Edition", "zh"),
        )
        assertFalse(
            isValidTranslation(
                "Unofficial Hongguo short drama Android client",
                "Unofficial Hongguo short drama Android client.",
                "zh",
            ),
        )
    }

    @Test
    fun chineseResultForChineseTargetIsAccepted() {
        assertTrue(isValidTranslation("Red Fruit TV Edition", "红果TV版", "zh"))
        assertTrue(
            isValidTranslation(
                "Unofficial Hongguo short drama Android client",
                "非官方红果短剧 Android 客户端",
                "zh-Hans",
            ),
        )
    }

    @Test
    fun mixedTextWithChineseResultIsAccepted() {
        assertTrue(
            isValidTranslation(
                "Hongguo TV client with offline cache",
                "红果TV客户端，带离线缓存",
                "zh",
            ),
        )
    }

    @Test
    fun chineseOriginalAndNonChineseTargetPass() {
        assertTrue(isValidTranslation("非官方红果短剧客户端", "非官方红果短剧客户端", "zh"))
        assertTrue(isValidTranslation("Red Fruit TV Edition", "Red Fruit TV Edition", "en"))
    }

    @Test
    fun blankAndCodeOnlyCases() {
        assertFalse(isValidTranslation("Red Fruit TV Edition", " ", "zh"))
        assertTrue(isValidTranslation("`v1.2.3` https://example.com", "`v1.2.3` https://example.com", "zh"))
    }

    @Test
    fun fallbackOnlyForShortNonChineseText() {
        assertTrue(shouldTryFallbackProvider("Red Fruit TV Edition", "zh"))
        assertFalse(shouldTryFallbackProvider("x".repeat(121), "zh"))
        assertFalse(shouldTryFallbackProvider("非官方红果短剧客户端应用", "zh"))
        assertFalse(shouldTryFallbackProvider("Red Fruit TV Edition", "en"))
    }

    @Test
    fun offlineAndRateLimitedStopProviderLoop() {
        assertTrue(isOfflineOrRateLimited(Exception("Bing HTTP 429")))
        assertTrue(isOfflineOrRateLimited(Exception("UnknownHostException: cn.bing.com")))
        assertFalse(isOfflineOrRateLimited(Exception("Bing HTTP 401")))
    }
}
