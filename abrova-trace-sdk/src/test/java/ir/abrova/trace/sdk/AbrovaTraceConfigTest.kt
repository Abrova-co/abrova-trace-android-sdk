package ir.abrova.trace.sdk

import org.junit.Assert.*
import org.junit.Test

class AbrovaTraceConfigTest {

    // --- Valid API Key Prefixes ---

    @Test
    fun `config accepts ab_live_ api key`() {
        val config = AbrovaTraceConfig(apiKey = "ab_live_abc123")
        assertEquals("ab_live_abc123", config.apiKey)
    }

    @Test
    fun `a problem is named for legacy nl_live_ api key`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "nl_live_abc123")).problem)
    }

    @Test
    fun `a problem is named for ab_test_ api key`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_test_abc123")).problem)
    }

    // --- Invalid API Keys ---

    @Test
    fun `a problem is named for blank api key`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "")).problem)
    }

    @Test
    fun `a problem is named for whitespace-only api key`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "   ")).problem)
    }

    @Test
    fun `a problem is named for api key with invalid prefix`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "invalid_key_123")).problem)
    }

    @Test
    fun `a problem is named for api key with sk_ prefix`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "sk_live_abc123")).problem)
    }

    // --- Default Values ---

    @Test
    fun `config has correct default values`() {
        val config = AbrovaTraceConfig(apiKey = "ab_live_test")
        assertEquals("production", config.environment)
        assertNull(config.release)
        assertFalse(config.debug)
        assertTrue(config.enabled)
        assertTrue(config.captureUncaughtExceptions)
        assertTrue(config.captureSignalCrashes)
        assertTrue(config.captureAnr)
        assertEquals(5000L, config.anrTimeoutMs)
        assertEquals(20, config.maxBreadcrumbs)
        assertEquals(30, config.httpTimeout)
        assertTrue(config.enableOfflineStorage)
        assertEquals(1.0f, config.sampleRate, 0.001f)
    }

    // --- Parameter Validation ---

    @Test
    fun `a problem is named for zero maxBreadcrumbs`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", maxBreadcrumbs = 0)).problem)
    }

    @Test
    fun `a problem is named for negative maxBreadcrumbs`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", maxBreadcrumbs = -1)).problem)
    }

    @Test
    fun `a problem is named for zero httpTimeout`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", httpTimeout = 0)).problem)
    }

    @Test
    fun `a problem is named for negative httpTimeout`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", httpTimeout = -5)).problem)
    }

    @Test
    fun `a problem is named for sampleRate below 0`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", sampleRate = -0.1f)).problem)
    }

    @Test
    fun `a problem is named for sampleRate above 1`() {
        assertNotNull((AbrovaTraceConfig(apiKey = "ab_live_test", sampleRate = 1.1f)).problem)
    }

    @Test
    fun `config accepts sampleRate at boundaries`() {
        val configZero = AbrovaTraceConfig(apiKey = "ab_live_test", sampleRate = 0.0f)
        assertEquals(0.0f, configZero.sampleRate, 0.001f)

        val configOne = AbrovaTraceConfig(apiKey = "ab_live_test", sampleRate = 1.0f)
        assertEquals(1.0f, configOne.sampleRate, 0.001f)
    }

    @Test
    fun `config accepts valid custom values`() {
        val config = AbrovaTraceConfig(
            apiKey = "ab_live_custom",
            environment = "staging",
            release = "1.2.3",
            debug = true,
            enabled = false,
            captureUncaughtExceptions = false,
            captureSignalCrashes = false,
            captureAnr = false,
            anrTimeoutMs = 10000L,
            maxBreadcrumbs = 50,
            httpTimeout = 60,
            enableOfflineStorage = false,
            sampleRate = 0.5f
        )

        assertEquals("ab_live_custom", config.apiKey)
        assertEquals("staging", config.environment)
        assertEquals("1.2.3", config.release)
        assertTrue(config.debug)
        assertFalse(config.enabled)
        assertFalse(config.captureUncaughtExceptions)
        assertFalse(config.captureSignalCrashes)
        assertFalse(config.captureAnr)
        assertEquals(10000L, config.anrTimeoutMs)
        assertEquals(50, config.maxBreadcrumbs)
        assertEquals(60, config.httpTimeout)
        assertFalse(config.enableOfflineStorage)
        assertEquals(0.5f, config.sampleRate, 0.001f)
    }

    // --- Builder ---

    @Test
    fun `builder creates config with defaults`() {
        val config = AbrovaTraceConfig.Builder("ab_live_builder").build()
        assertEquals("ab_live_builder", config.apiKey)
        assertEquals("production", config.environment)
        assertNull(config.release)
        assertFalse(config.debug)
        assertTrue(config.enabled)
    }

    @Test
    fun `builder sets all properties`() {
        val config = AbrovaTraceConfig.Builder("ab_live_builder")
            .environment("development")
            .release("2.0.0")
            .debug(true)
            .enabled(false)
            .captureUncaughtExceptions(false)
            .captureSignalCrashes(false)
            .captureAnr(false)
            .anrTimeoutMs(8000L)
            .maxBreadcrumbs(100)
            .httpTimeout(45)
            .enableOfflineStorage(false)
            .sampleRate(0.75f)
            .build()

        assertEquals("ab_live_builder", config.apiKey)
        assertEquals("development", config.environment)
        assertEquals("2.0.0", config.release)
        assertTrue(config.debug)
        assertFalse(config.enabled)
        assertFalse(config.captureUncaughtExceptions)
        assertFalse(config.captureSignalCrashes)
        assertFalse(config.captureAnr)
        assertEquals(8000L, config.anrTimeoutMs)
        assertEquals(100, config.maxBreadcrumbs)
        assertEquals(45, config.httpTimeout)
        assertFalse(config.enableOfflineStorage)
        assertEquals(0.75f, config.sampleRate, 0.001f)
    }

    @Test
    fun `the builder reports a problem with api key on build`() {
        assertNotNull((AbrovaTraceConfig.Builder("bad_key").build()).problem)
    }

    @Test
    fun `the builder reports a problem with sampleRate on build`() {
        assertNotNull((AbrovaTraceConfig.Builder("ab_live_test").sampleRate(2.0f).build()).problem)
    }

    // --- Companion ---

    @Test
    fun `simple factory creates config with defaults`() {
        val config = AbrovaTraceConfig.simple("ab_live_simple")
        assertEquals("ab_live_simple", config.apiKey)
        assertEquals("production", config.environment)
        assertTrue(config.enabled)
    }

    // --- Data Class Equality ---

    @Test
    fun `configs with same values are equal`() {
        val config1 = AbrovaTraceConfig(apiKey = "ab_live_test", environment = "staging")
        val config2 = AbrovaTraceConfig(apiKey = "ab_live_test", environment = "staging")
        assertEquals(config1, config2)
    }

    @Test
    fun `configs with different values are not equal`() {
        val config1 = AbrovaTraceConfig(apiKey = "ab_live_test", environment = "staging")
        val config2 = AbrovaTraceConfig(apiKey = "ab_live_test", environment = "production")
        assertNotEquals(config1, config2)
    }

    @Test
    fun `config copy works correctly`() {
        val original = AbrovaTraceConfig(apiKey = "ab_live_test", debug = false)
        val copy = original.copy(debug = true)
        assertFalse(original.debug)
        assertTrue(copy.debug)
        assertEquals(original.apiKey, copy.apiKey)
    }

    // --- Release health ---

    @Test
    fun `release health is on by default`() {
        assertTrue(AbrovaTraceConfig(apiKey = "ab_live_test").enableReleaseHealth)
        assertTrue(AbrovaTraceConfig.Builder("ab_live_test").build().enableReleaseHealth)
    }

    @Test
    fun `release health can be turned off`() {
        assertFalse(AbrovaTraceConfig(apiKey = "ab_live_test", enableReleaseHealth = false).enableReleaseHealth)
        assertFalse(AbrovaTraceConfig.Builder("ab_live_test").enableReleaseHealth(false).build().enableReleaseHealth)
    }

    @Test
    fun `a good config has no problem`() {
        assertNull(AbrovaTraceConfig(apiKey = "ab_live_test").problem)
    }
}
