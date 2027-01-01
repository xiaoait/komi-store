package zed.rainxch.core.data.network

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ForgeRateLimitBreakerTest {
    @Test
    fun anonymousCooldownNeverBlocksTokenedCalls() {
        val host = "breaker-test.example"
        ForgeRateLimitBreaker.clear(host)
        ForgeRateLimitBreaker.trip(host, retryAfterSeconds = 600)
        assertNotNull(ForgeRateLimitBreaker.remainingSeconds(host, tokenStored = false))
        assertNull(ForgeRateLimitBreaker.remainingSeconds(host, tokenStored = true))
        ForgeRateLimitBreaker.clear(host)
        assertNull(ForgeRateLimitBreaker.remainingSeconds(host, tokenStored = false))
    }
}
