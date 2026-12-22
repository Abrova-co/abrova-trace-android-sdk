package ir.abrova.trace.sdk.compat

import ir.abrova.trace.sdk.AbrovaTrace
import ir.abrova.trace.sdk.models.MessageLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** Kotlin calls written for earlier versions still compile and pick the same function; level can be named. */
class KotlinCallersTest {

    @Test
    fun `earlier calls and the level call compile`() {
        val e = IllegalStateException("x")
        val answers = mutableListOf<String?>()

        // The SDK is not started here: each callback says so, nothing is sent.
        AbrovaTrace.captureException(e)
        AbrovaTrace.captureException(e, "m")
        AbrovaTrace.captureException(e, null)
        AbrovaTrace.captureException(e, extra = mapOf("k" to 1), tags = mapOf("t" to "v"))
        AbrovaTrace.captureException(e, "m", emptyMap(), emptyMap()) { _, msg -> answers += msg }
        AbrovaTrace.captureException(e) { _, msg -> answers += msg }

        AbrovaTrace.captureException(e, level = MessageLevel.WARNING)
        AbrovaTrace.captureException(e, "m", level = MessageLevel.WARNING) { _, msg -> answers += msg }
        AbrovaTrace.captureException(e, level = MessageLevel.ERROR, callback = { _, msg -> answers += msg })

        assertEquals(List(4) { "SDK not initialized" }, answers)
    }
}
