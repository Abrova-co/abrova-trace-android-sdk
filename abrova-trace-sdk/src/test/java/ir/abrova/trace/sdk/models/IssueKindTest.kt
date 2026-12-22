package ir.abrova.trace.sdk.models

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

/**
 * Every report carries `kind`, and it is the kind Abrova Trace already gives the same report
 * when `kind` is missing.
 */
class IssueKindTest {

    private fun json(error: AbrovaTraceError) = JsonParser.parseString(Gson().toJson(error.toMap())).asJsonObject

    // --- Automatic reports ---

    @Test
    fun `uncaught exception is a crash and keeps level error`() {
        val error = AbrovaTraceError.fromThrowable(
            IllegalStateException("boom"),
            extra = mapOf("thread_name" to "main", "error_type" to "uncaught_exception")
        )
        assertEquals("crash", error.kind)
        assertEquals("error", error.level)
        val body = json(error)
        assertEquals("crash", body["kind"].asString)
        assertEquals("error", body["level"].asString)
    }

    @Test
    fun `ANR watchdog report is a freeze and keeps level error`() {
        val error = AbrovaTraceError.anr(stackTrace = "main@1", anrDurationMs = 5000)
        assertEquals("freeze", error.kind)
        assertEquals("error", error.level)
        // The SDK adds context with copy(): the kind stays.
        val enriched = error.copy(extra = mapOf("user_id" to "u1") + error.extra, tags = mapOf("a" to "b"))
        assertEquals("freeze", json(enriched)["kind"].asString)
    }

    @Test
    fun `native crash from the previous session is a crash`() {
        val error = AbrovaTraceError.nativeCrash(crashInfo = "SIGSEGV")
        assertEquals("crash", error.kind)
        assertEquals("fatal", error.level)
    }

    @Test
    fun `exit info native and jvm crashes are crashes, exit info ANR is a freeze`() {
        fun exitInfo(reason: String) = AbrovaTraceError(
            message = "Native crash: x",
            level = MessageLevel.FATAL.value,
            extra = mapOf("error_type" to "native_crash", "exit_reason" to reason, "crash_reporter" to "application_exit_info")
        )
        assertEquals("crash", exitInfo("crash_native").kind)
        assertEquals("crash", exitInfo("crash_jvm").kind)
        assertEquals("freeze", exitInfo("anr").kind)
        assertEquals("fatal", exitInfo("anr").level)
    }

    // --- Manual reports ---

    @Test
    fun `captured exception is an error with level error by default`() {
        val error = AbrovaTraceError.fromThrowable(RuntimeException("x"), extra = mapOf("order" to 1))
        assertEquals("error", error.kind)
        assertEquals("error", error.level)
        assertEquals("error", json(error)["kind"].asString)
    }

    @Test
    fun `captured exception with level warning is a warning`() {
        // What captureException(e, level = MessageLevel.WARNING) sends.
        val error = AbrovaTraceError.fromThrowable(RuntimeException("x")).copy(level = MessageLevel.WARNING.value)
        val body = json(error)
        assertEquals("warning", body["kind"].asString)
        assertEquals("warning", body["level"].asString)
    }

    @Test
    fun `captured exception with level error is the same as the default`() {
        val plain = AbrovaTraceError.fromThrowable(RuntimeException("x"))
        val withLevel = plain.copy(level = MessageLevel.ERROR.value)
        assertEquals(plain.toMap(), withLevel.toMap())
    }

    @Test
    fun `captured message keeps its level, warning is a warning, the rest are errors`() {
        assertEquals("info", AbrovaTraceError.message("m").level)
        assertEquals("error", AbrovaTraceError.message("m").kind)
        assertEquals("warning", AbrovaTraceError.message("m", MessageLevel.WARNING).kind)
        assertEquals("error", AbrovaTraceError.message("m", MessageLevel.ERROR).kind)
        assertEquals("error", AbrovaTraceError.message("m", MessageLevel.FATAL).kind)
        assertEquals("error", AbrovaTraceError.message("m", MessageLevel.DEBUG).kind)
    }

    @Test
    fun `kind does not change any other field of the body`() {
        val error = AbrovaTraceError(message = "m", extra = mapOf("k" to "v"))
        val map = error.toMap()
        assertEquals("error", map["kind"])
        assertEquals(
            setOf("message", "platform", "environment", "timestamp", "breadcrumbs", "extra", "level", "tags", "event_id", "kind"),
            map.keys
        )
    }

    // --- The same rules as Abrova Trace for a report without kind ---

    @Test
    fun `matches the server rules`() {
        fun k(level: String = "error", platform: String = "android", extra: Map<String, Any?> = emptyMap()) =
            IssueKind.of(level, platform, extra)

        assertEquals("freeze", k(extra = mapOf("error_type" to "anr")))
        assertEquals("freeze", k(extra = mapOf("exit_reason" to "anr", "error_type" to "native_crash")))
        assertEquals("freeze", k(extra = mapOf("crashType" to "unresponsive")))
        for (t in listOf("uncaught_exception", "uncaughtException", "async_zone_error", "isolate_error",
            "isolate_error_unexpected_format", "native_crash")) {
            assertEquals(t, "crash", k(extra = mapOf("error_type" to t)))
        }
        assertEquals("crash", k(extra = mapOf("crashType" to "abnormal_termination")))
        assertEquals("crash", k(extra = mapOf("errorBoundary" to true)))
        assertEquals("error", k(extra = mapOf("errorBoundary" to "true")))
        assertEquals("crash", k(platform = "flutter", extra = mapOf("library" to "widgets")))
        assertEquals("crash", k(platform = "flutter_android", extra = mapOf("widget_tree" to "x")))
        assertEquals("error", k(platform = "android", extra = mapOf("library" to "widgets")))
        assertEquals("error", k(platform = "flutter", extra = mapOf("library" to null)))
        assertEquals("error", k(platform = "flutter", extra = mapOf("library" to "w", "error_type" to "x")))
        // A crash or freeze mark wins over level
        assertEquals("crash", k(level = "warning", extra = mapOf("error_type" to "uncaught_exception")))
        assertEquals("warning", k(level = "warning"))
        assertEquals("warning", k(level = "warn"))
        assertEquals("warning", k(level = "", extra = mapOf("level" to "warning")))
        assertEquals("error", k(level = "fatal"))
        assertEquals("error", k(level = "info"))
        assertEquals("error", k(extra = mapOf("error_type" to 5)))
        assertEquals("error", k(extra = mapOf("error_type" to "SomethingElse")))
    }
}
