package zed.rainxch.core.data.repository

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoTranslateLatchTest {
    @Test
    fun a_latched_true_survives_a_later_false_read() {
        // Writer sequence from the phone video: cards translated, then a
        // false setting read flipped them back to English.
        assertTrue(resolveLatchedAutoTranslateEnabled(raw = true, latch = null))
        assertTrue(resolveLatchedAutoTranslateEnabled(raw = false, latch = true))
    }

    @Test
    fun an_unlatched_false_stays_false() {
        assertFalse(resolveLatchedAutoTranslateEnabled(raw = false, latch = null))
        assertFalse(resolveLatchedAutoTranslateEnabled(raw = false, latch = false))
    }
}
