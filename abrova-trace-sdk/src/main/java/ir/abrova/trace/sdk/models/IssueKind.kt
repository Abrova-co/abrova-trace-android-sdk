package ir.abrova.trace.sdk.models

/**
 * What a report is: a crash, a freeze (ANR), an error or a warning.
 * Sent as `kind` with every error report.
 */
object IssueKind {
    const val CRASH = "crash"
    const val FREEZE = "freeze"
    const val ERROR = "error"
    const val WARNING = "warning"

    /** error_type values of uncaught errors that end the app. */
    private val CRASH_TYPES = setOf(
        "uncaught_exception",
        "uncaughtException",
        "async_zone_error",
        "isolate_error",
        "isolate_error_unexpected_format",
        "native_crash"
    )

    /**
     * The kind of a report, read from the marks it carries (`extra.error_type`,
     * `extra.exit_reason`, `level`, ...).
     */
    @JvmStatic
    fun of(level: String?, platform: String?, extra: Map<String, Any?>): String {
        val type = extra["error_type"] as? String ?: ""

        if (type == "anr" || extra["exit_reason"] == "anr" || extra["crashType"] == "unresponsive") return FREEZE

        if (type in CRASH_TYPES) return CRASH
        if (extra["crashType"] == "abnormal_termination" || extra["errorBoundary"] == true) return CRASH
        if (type.isEmpty() && (platform ?: "").startsWith("flutter") &&
            (extra["library"] != null || extra["widget_tree"] != null)
        ) {
            return CRASH
        }

        val lvl = level?.takeIf { it.isNotEmpty() } ?: (extra["level"] as? String ?: "")
        if (lvl == "warning" || lvl == "warn") return WARNING
        return ERROR
    }
}
