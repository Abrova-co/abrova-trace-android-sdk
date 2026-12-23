package ir.abrova.trace.sdk

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import ir.abrova.trace.sdk.models.*
import ir.abrova.trace.sdk.network.AbrovaTraceClient
import ir.abrova.trace.sdk.services.*
import ir.abrova.trace.sdk.utils.DeviceInfo
import ir.abrova.trace.sdk.utils.AbrovaTraceLogger
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AbrovaTrace Android SDK
 *
 * Error tracking SDK for Android applications.
 * Supports API 19+ (Android 4.4 KitKat and above).
 *
 * Usage:
 * ```kotlin
 * // In Application.onCreate()
 * AbrovaTrace.init(this, AbrovaTraceConfig.Builder("your-api-key")
 *     .environment("production")
 *     .debug(BuildConfig.DEBUG)
 *     .build())
 *
 * // Capture exceptions
 * AbrovaTrace.captureException(exception)
 *
 * // Capture messages
 * AbrovaTrace.captureMessage("User completed onboarding", MessageLevel.INFO)
 *
 * // Add breadcrumbs
 * AbrovaTrace.addBreadcrumb("Button clicked", BreadcrumbType.USER)
 * ```
 */
object AbrovaTrace {

    @Volatile
    private var config: AbrovaTraceConfig? = null
    @Volatile
    private var client: AbrovaTraceClient? = null
    private var context: Context? = null
    private var nativeCrashReporter: NativeCrashReporter? = null
    private var handledCrashMarkers: HandledCrashMarkers? = null
    private var anrWatchdog: ANRWatchdogService? = null

    // Set once the app has drawn a frame after its first screen came up; the freeze watch starts then.
    private val firstFrameDrawn = AtomicBoolean(false)
    private val firstFrameWatch = AtomicBoolean(false)

    private val isInitialized = AtomicBoolean(false)
    private var originalExceptionHandler: Thread.UncaughtExceptionHandler? = null
    private var releaseHealth: ReleaseHealth? = null

    // Used for errors when release health is off (or not reporting in this process).
    private val fallbackSessionId: String = UUID.randomUUID().toString()

    // The id sent with every error as session_id: the release health session when it is on.
    private val sessionId: String
        get() = releaseHealth?.sessionId ?: fallbackSessionId

    @Volatile
    private var userId: String? = null

    @Volatile
    private var userAgent: String? = null

    @Volatile
    private var currentActivityName: String? = null

    // Written by the app from any thread while reports are made on others: every use holds the map's lock.
    private val extraValues = LinkedHashMap<String, Any?>()
    private val tagValues = LinkedHashMap<String, String>()
    private val extraContext: Map<String, Any?> get() = synchronized(extraValues) { LinkedHashMap(extraValues) }
    private val tags: Map<String, String> get() = synchronized(tagValues) { LinkedHashMap(tagValues) }

    @Volatile
    private var logService: LogService? = null

    // ==================== INITIALIZATION ====================

    /**
     * Initialize AbrovaTrace SDK
     *
     * @param context Application context
     * @param config SDK configuration
     */
    @JvmStatic
    fun init(context: Context, config: AbrovaTraceConfig) {
        config.problem?.let {
            AbrovaTraceLogger.error("Turned off: $it")
            return
        }
        if (isInitialized.getAndSet(true)) {
            // Started earlier (e.g. by a Flutter app at process start, with the configuration of its last launch):
            // the app's own configuration wins.
            reconfigure(context, config)
            return
        }

        this.context = context.applicationContext
        this.config = config
        this.client = AbrovaTraceClient(config)
        this.userAgent = DeviceInfo.getUserAgent(context)

        // Set debug mode
        AbrovaTraceLogger.isDebugEnabled = config.debug

        AbrovaTraceLogger.info("Initializing AbrovaTrace SDK v${BuildConfig.SDK_VERSION}")
        AbrovaTraceLogger.debug("Config: API Key=${config.apiKey.take(10)}..., env=${config.environment}")

        if (!config.enabled) {
            AbrovaTraceLogger.info("AbrovaTrace SDK is disabled")
            return
        }
        start(context, config)
    }

    /** Whether the parts that run once per process (handlers, watchdogs, exit records) were set up. */
    private var started = false

    @Synchronized
    private fun start(context: Context, config: AbrovaTraceConfig) {
        if (started) return
        started = true

        // Configure breadcrumbs
        BreadcrumbService.setMaxBreadcrumbs(config.maxBreadcrumbs)

        // Offline storage: keep errors that cannot be sent while the network
        // is down, and resend what an earlier session left behind.
        setupOfflineStorage()

        // Where the uncaught exception handler notes the crashes it reported,
        // so the exit records read below are not reported a second time.
        if (config.captureSignalCrashes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appContext = context.applicationContext
            handledCrashMarkers = HandledCrashMarkers({ storageDirectory(appContext) })
        }

        // Release health: one session per launch, crash-free sessions per release.
        if (config.enableReleaseHealth) {
            setupReleaseHealth()
        }

        // Setup uncaught exception handler (real JVM/Kotlin crashes)
        if (config.captureUncaughtExceptions) {
            setupUncaughtExceptionHandler()
        }

        // Native crash reporting via ApplicationExitInfo (API 30+).
        // Drains any REASON_CRASH / REASON_CRASH_NATIVE / REASON_ANR exit
        // records that occurred since the previous launch.
        if (config.captureSignalCrashes) {
            setupNativeCrashReporting()
        }

        // Setup ANR detection
        if (config.captureAnr) {
            setupAnrDetection()
        }

        // Setup lifecycle callbacks
        setupLifecycleCallbacks()

        // Add system breadcrumb
        BreadcrumbService.addSystem("AbrovaTrace SDK initialized", mapOf(
            "sdk_version" to BuildConfig.SDK_VERSION,
            "environment" to config.environment
        ))

        AbrovaTraceLogger.info("AbrovaTrace SDK initialized successfully")
    }

    /**
     * A second init with another configuration: it replaces the first one (key, release, environment, server, on or
     * off) instead of being ignored. What runs once per process (crash handler, exit records) stays; it reads the
     * configuration in use when it reports. The same configuration again changes nothing.
     */
    @Synchronized
    private fun reconfigure(context: Context, newConfig: AbrovaTraceConfig) {
        if (config == newConfig) {
            AbrovaTraceLogger.debug("AbrovaTrace already initialized with this configuration")
            return
        }
        val oldClient = client
        this.context = this.context ?: context.applicationContext
        this.config = newConfig
        this.client = AbrovaTraceClient(newConfig)
        AbrovaTraceLogger.isDebugEnabled = newConfig.debug
        try {
            oldClient?.shutdown()
        } catch (_: Throwable) {
        }
        if (!newConfig.enabled) {
            anrWatchdog?.stop()
            anrWatchdog = null
            AbrovaTraceLogger.info("AbrovaTrace SDK turned off by the new configuration")
            return
        }
        if (!started) {
            start(context, newConfig)
            AbrovaTraceLogger.info("AbrovaTrace SDK started with the new configuration")
            return
        }
        BreadcrumbService.setMaxBreadcrumbs(newConfig.maxBreadcrumbs)
        setupOfflineStorage()
        anrWatchdog?.stop()
        anrWatchdog = null
        if (newConfig.captureAnr) setupAnrDetection()
        if (newConfig.captureUncaughtExceptions && !uncaughtHandlerInstalled) setupUncaughtExceptionHandler()
        AbrovaTraceLogger.info("AbrovaTrace SDK configuration updated")
    }

    /**
     * Initialize with simple API key string
     */
    @JvmStatic
    fun init(context: Context, apiKey: String) {
        init(context, AbrovaTraceConfig.simple(apiKey))
    }

    /**
     * Check if SDK is initialized
     */
    @JvmStatic
    fun isInitialized(): Boolean = isInitialized.get()

    // ==================== ERROR CAPTURE ====================

    /**
     * Capture an exception
     *
     * @param throwable The exception to capture
     * @param message Optional custom message
     * @param extra Additional context data
     * @param tags Tags for categorization
     * @param callback Callback with success status
     */
    @JvmStatic
    @JvmOverloads
    fun captureException(
        throwable: Throwable,
        message: String? = null,
        extra: Map<String, Any?> = emptyMap(),
        tags: Map<String, String> = emptyMap(),
        callback: ((Boolean, String?) -> Unit)? = null
    ) {
        captureExceptionWithLevel(throwable, message, extra, tags, null, callback)
    }

    /**
     * Capture an exception with a severity level. Pass [MessageLevel.WARNING]
     * to report it as a warning:
     *
     * ```kotlin
     * AbrovaTrace.captureException(e, level = MessageLevel.WARNING)
     * ```
     *
     * Java: `AbrovaTrace.captureException(e, null, extra, tags, MessageLevel.WARNING, null)`.
     *
     * @param throwable The exception to capture
     * @param message Optional custom message
     * @param extra Additional context data
     * @param tags Tags for categorization
     * @param level Severity: [MessageLevel.ERROR] (what the other `captureException` sends) or [MessageLevel.WARNING]
     * @param callback Callback with success status
     */
    @JvmStatic
    fun captureException(
        throwable: Throwable,
        message: String? = null,
        extra: Map<String, Any?> = emptyMap(),
        tags: Map<String, String> = emptyMap(),
        level: MessageLevel,
        callback: ((Boolean, String?) -> Unit)? = null
    ) {
        captureExceptionWithLevel(throwable, message, extra, tags, level, callback)
    }

    /** [level] null: the report keeps the level it always had. */
    private fun captureExceptionWithLevel(
        throwable: Throwable,
        message: String?,
        extra: Map<String, Any?>,
        tags: Map<String, String>,
        level: MessageLevel?,
        callback: ((Boolean, String?) -> Unit)?
    ) {
        if (!ensureInitialized()) {
            callback?.invoke(false, "SDK not initialized")
            return
        }

        val cfg = config ?: return

        // Apply sample rate
        if (cfg.sampleRate < 1.0f && Math.random() > cfg.sampleRate) {
            AbrovaTraceLogger.debug("Error dropped due to sample rate")
            callback?.invoke(false, "Dropped due to sample rate")
            return
        }

        // Add error breadcrumb
        BreadcrumbService.addError("Exception: ${throwable.javaClass.simpleName}", mapOf(
            "message" to throwable.message
        ))

        val error = AbrovaTraceError.fromThrowable(
            throwable = throwable,
            message = message,
            environment = cfg.environment,
            releaseVersion = cfg.release ?: DeviceInfo.getAppVersion(context!!),
            userAgent = userAgent,
            breadcrumbs = BreadcrumbService.getBreadcrumbs(),
            extra = extraContext + extra + mapOf(
                "user_id" to userId,
                "session_id" to sessionId,
                "device_info" to DeviceInfo.getDeviceInfo()
            ),
            tags = this.tags + tags,
            url = currentActivityName?.let { "android://$it" }
        ).let { if (level == null) it else it.copy(level = level.value) }

        client?.sendError(error, callback)
    }

    /**
     * Capture a message
     *
     * @param message The message to capture
     * @param level Message severity level
     * @param extra Additional context data
     * @param tags Tags for categorization
     * @param callback Callback with success status
     */
    @JvmStatic
    @JvmOverloads
    fun captureMessage(
        message: String,
        level: MessageLevel = MessageLevel.INFO,
        extra: Map<String, Any?> = emptyMap(),
        tags: Map<String, String> = emptyMap(),
        callback: ((Boolean, String?) -> Unit)? = null
    ) {
        if (!ensureInitialized()) {
            callback?.invoke(false, "SDK not initialized")
            return
        }

        val cfg = config ?: return

        val msg = AbrovaTraceError.message(
            message = message,
            level = level,
            environment = cfg.environment,
            releaseVersion = cfg.release ?: DeviceInfo.getAppVersion(context!!),
            userAgent = userAgent,
            breadcrumbs = BreadcrumbService.getBreadcrumbs(),
            extra = extraContext + extra + mapOf(
                "user_id" to userId,
                "session_id" to sessionId,
                "device_info" to DeviceInfo.getDeviceInfo()
            ),
            tags = this.tags + tags,
            url = currentActivityName?.let { "android://$it" }
        )

        client?.sendMessage(msg, callback)
    }

    // ==================== BREADCRUMBS ====================

    /**
     * Add a breadcrumb
     */
    @JvmStatic
    @JvmOverloads
    fun addBreadcrumb(message: String, type: BreadcrumbType = BreadcrumbType.INFO, data: Map<String, Any?> = emptyMap()) {
        BreadcrumbService.add(message, type, data)
    }

    /**
     * Add a navigation breadcrumb
     */
    @JvmStatic
    fun addNavigationBreadcrumb(from: String?, to: String) {
        BreadcrumbService.addNavigation(from, to)
    }

    /**
     * Add a user action breadcrumb
     */
    @JvmStatic
    @JvmOverloads
    fun addUserBreadcrumb(action: String, data: Map<String, Any?> = emptyMap()) {
        BreadcrumbService.addUser(action, data)
    }

    /**
     * Add an HTTP request breadcrumb
     */
    @JvmStatic
    @JvmOverloads
    fun addHttpBreadcrumb(method: String, url: String, statusCode: Int? = null, duration: Long? = null) {
        BreadcrumbService.addHttp(method, url, statusCode, duration)
    }

    /**
     * Clear all breadcrumbs
     */
    @JvmStatic
    fun clearBreadcrumbs() {
        BreadcrumbService.clear()
    }

    // ==================== CONTEXT & TAGS ====================

    /**
     * Set the user ID
     */
    @JvmStatic
    fun setUserId(id: String?) {
        userId = id
        if (id != null) {
            BreadcrumbService.addSystem("User ID set", mapOf("user_id" to id))
        }
    }

    /**
     * Get current user ID
     */
    @JvmStatic
    fun getUserId(): String? = userId

    /**
     * Set extra context data
     */
    @JvmStatic
    fun setExtra(key: String, value: Any?) {
        synchronized(extraValues) { extraValues[key] = value }
    }

    /**
     * Set multiple extra context values
     */
    @JvmStatic
    fun setExtras(extras: Map<String, Any?>) {
        synchronized(extraValues) { extraValues.putAll(extras) }
    }

    /**
     * Clear extra context
     */
    @JvmStatic
    fun clearExtras() {
        synchronized(extraValues) { extraValues.clear() }
    }

    /**
     * Set a tag
     */
    @JvmStatic
    fun setTag(key: String, value: String) {
        synchronized(tagValues) { tagValues[key] = value }
    }

    /**
     * Set multiple tags
     */
    @JvmStatic
    fun setTags(newTags: Map<String, String>) {
        synchronized(tagValues) { tagValues.putAll(newTags) }
    }

    /**
     * Clear all tags
     */
    @JvmStatic
    fun clearTags() {
        synchronized(tagValues) { tagValues.clear() }
    }

    // ==================== PERFORMANCE / APM ====================

    /**
     * Report a performance span (for APM tracking)
     *
     * This method sends HTTP request timing data to AbrovaTrace APM.
     *
     * @param method HTTP method (GET, POST, etc.)
     * @param url Request URL
     * @param statusCode HTTP status code (null if request failed)
     * @param durationMs Duration in milliseconds
     * @param startTime Start time in milliseconds since epoch
     * @param errorMessage Error message if request failed
     * @param tags Additional tags for filtering
     */
    @JvmStatic
    @JvmOverloads
    fun reportPerformanceSpan(
        method: String,
        url: String,
        statusCode: Int?,
        durationMs: Long,
        startTime: Long,
        errorMessage: String? = null,
        tags: Map<String, String> = emptyMap()
    ) {
        if (!ensureInitialized()) return

        val cfg = config ?: return

        val span = PerformanceSpan.fromHttpRequest(
            method = method,
            url = url,
            statusCode = statusCode,
            durationMs = durationMs,
            startTime = startTime,
            environment = cfg.environment,
            releaseVersion = cfg.release ?: DeviceInfo.getAppVersion(context!!),
            tags = this.tags + tags
        ).let {
            if (errorMessage != null) {
                it.copy(status = "error", errorMessage = errorMessage)
            } else {
                it
            }
        }

        client?.sendPerformanceSpan(span)
    }

    /**
     * Report a PerformanceSpan object directly (for DB queries, custom operations, etc.)
     *
     * @param span The PerformanceSpan to report
     * @param callback Optional callback with success status
     */
    @JvmStatic
    fun reportPerformanceSpan(
        span: PerformanceSpan,
        callback: ((Boolean, String?) -> Unit)? = null
    ) {
        if (!ensureInitialized()) return

        val cfg = config ?: return

        val enrichedSpan = span.copy(
            environment = span.environment ?: cfg.environment,
            releaseVersion = span.releaseVersion ?: cfg.release ?: DeviceInfo.getAppVersion(context!!),
            tags = this.tags + span.tags
        )

        client?.sendPerformanceSpan(enrichedSpan, callback)
    }

    /**
     * Report multiple performance spans in a batch
     *
     * @param spans List of PerformanceSpan objects
     * @param callback Optional callback with success status
     */
    @JvmStatic
    fun reportPerformanceSpanBatch(
        spans: List<PerformanceSpan>,
        callback: ((Boolean, String?) -> Unit)? = null
    ) {
        if (!ensureInitialized()) return

        val cfg = config ?: return

        val enrichedSpans = spans.map { span ->
            span.copy(
                environment = span.environment ?: cfg.environment,
                releaseVersion = span.releaseVersion ?: cfg.release ?: DeviceInfo.getAppVersion(context!!),
                tags = this.tags + span.tags
            )
        }

        client?.sendPerformanceSpanBatch(enrichedSpans, callback)
    }

    /**
     * Track a synchronous operation and automatically report it as a performance span
     *
     * @param operation Name of the operation
     * @param operationType Type of operation (default: "custom")
     * @param tags Additional tags
     * @param block The operation to execute and time
     * @return The result of the operation
     */
    @JvmStatic
    @JvmOverloads
    fun <T> trackOperation(
        operation: String,
        operationType: String = "custom",
        tags: Map<String, String> = emptyMap(),
        block: () -> T
    ): T {
        val startTime = System.currentTimeMillis()
        var status = "ok"
        var errorMessage: String? = null

        return try {
            val result = block()
            result
        } catch (e: Exception) {
            status = "error"
            errorMessage = e.message
            throw e
        } finally {
            val durationMs = System.currentTimeMillis() - startTime
            val span = PerformanceSpan.custom(
                operation = operation,
                durationMs = durationMs,
                startTime = startTime,
                operationType = operationType,
                status = status,
                errorMessage = errorMessage,
                tags = tags
            )
            reportPerformanceSpan(span)
        }
    }

    /**
     * Create a performance interceptor for OkHttp
     *
     * Usage:
     * ```kotlin
     * val client = OkHttpClient.Builder()
     *     .addInterceptor(AbrovaTrace.performanceInterceptor())
     *     .build()
     * ```
     */
    @JvmStatic
    @JvmOverloads
    fun performanceInterceptor(minDurationMs: Long = 0): okhttp3.Interceptor {
        return ir.abrova.trace.sdk.network.AbrovaTracePerformanceInterceptor(minDurationMs)
    }

    // ==================== LOGGING ====================

    /**
     * Enable logging with optional configuration
     *
     * @param sourceId Identifier for this log source (e.g., "my-android-app")
     * @param sourceName Human-readable name for this source
     * @param batchSize Number of logs to batch before sending (default: 50)
     * @param flushIntervalMs How often to flush logs in milliseconds (default: 5000)
     */
    @JvmStatic
    @JvmOverloads
    fun enableLogging(
        sourceId: String? = null,
        sourceName: String? = null,
        batchSize: Int = 50,
        flushIntervalMs: Long = 5000
    ) {
        if (!ensureInitialized()) return

        val cfg = config ?: return

        logService = LogService(
            apiKey = cfg.apiKey,
            sourceId = sourceId,
            sourceName = sourceName,
            platform = "android",
            environment = cfg.environment,
            release = cfg.release ?: DeviceInfo.getAppVersion(context!!),
            batchSize = batchSize,
            flushIntervalMs = flushIntervalMs,
            apiUrl = cfg.apiUrl
        )

        AbrovaTraceLogger.debug("Logging enabled with sourceId: $sourceId")
    }

    /**
     * Log a message with the specified level
     *
     * @param message The log message
     * @param level Log level (TRACE, DEBUG, INFO, WARN, ERROR, FATAL)
     * @param metadata Additional metadata to attach to the log
     */
    @JvmStatic
    @JvmOverloads
    fun log(
        message: String,
        level: LogLevel = LogLevel.INFO,
        metadata: Map<String, Any?>? = null
    ) {
        if (!ensureInitialized()) return

        // Auto-enable logging if not already enabled (once, whichever thread logs first)
        if (logService == null) {
            synchronized(this) { if (logService == null) enableLogging() }
        }

        logService?.log(message, level, metadata, userId)
    }

    /**
     * Log a trace-level message
     */
    @JvmStatic
    @JvmOverloads
    fun trace(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.TRACE, metadata)
    }

    /**
     * Log a debug-level message
     */
    @JvmStatic
    @JvmOverloads
    fun logDebug(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.DEBUG, metadata)
    }

    /**
     * Log an info-level message
     */
    @JvmStatic
    @JvmOverloads
    fun info(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.INFO, metadata)
    }

    /**
     * Log a warning-level message
     */
    @JvmStatic
    @JvmOverloads
    fun warn(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.WARN, metadata)
    }

    /**
     * Log an error-level message (for non-exception errors)
     */
    @JvmStatic
    @JvmOverloads
    fun logError(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.ERROR, metadata)
    }

    /**
     * Log a fatal-level message
     */
    @JvmStatic
    @JvmOverloads
    fun fatal(message: String, metadata: Map<String, Any?>? = null) {
        log(message, LogLevel.FATAL, metadata)
    }

    /**
     * Flush all pending logs immediately
     */
    @JvmStatic
    fun flushLogs(callback: ((Boolean) -> Unit)? = null) {
        logService?.flush(callback)
    }

    /**
     * Get the number of logs currently buffered
     */
    @JvmStatic
    fun getPendingLogCount(): Int = logService?.bufferSize ?: 0

    // ==================== LIFECYCLE ====================

    /**
     * Close the SDK (call on app termination for graceful shutdown)
     */
    @JvmStatic
    fun close() {
        AbrovaTraceLogger.debug("AbrovaTrace SDK closing...")

        // Flush and shutdown log service
        logService?.shutdown()

        // Stop ANR watchdog
        anrWatchdog?.stop()

        // Shutdown network client
        client?.shutdown()

        BreadcrumbService.addSystem("AbrovaTrace SDK closed")

        AbrovaTraceLogger.info("AbrovaTrace SDK closed")
    }

    // ==================== PRIVATE METHODS ====================

    private fun ensureInitialized(): Boolean {
        if (!isInitialized.get()) {
            AbrovaTraceLogger.error("AbrovaTrace SDK not initialized. Call AbrovaTrace.init() first.")
            return false
        }
        if (config?.enabled == false) {
            AbrovaTraceLogger.debug("AbrovaTrace SDK is disabled")
            return false
        }
        return true
    }

    private fun setupOfflineStorage() {
        try {
            val ctx = context ?: return
            val cfg = config ?: return
            val c = client ?: return

            // Null when enableOfflineStorage is off: nothing is stored and
            // the disk is not touched.
            val store = OfflineErrorStore.createIfEnabled(cfg) {
                // Runs on a background thread, on first use.
                storageDirectory(ctx)
            } ?: return

            c.offlineStore = store

            // Background pass over anything stored by an earlier session.
            c.flushStoredErrors()
        } catch (t: Throwable) {
            AbrovaTraceLogger.error("Offline storage setup failed: ${t.message}")
        }
    }

    /** App-private directory for the SDK's own files. Touches the disk. */
    private fun storageDirectory(ctx: Context): java.io.File? {
        val noBackup = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ctx.noBackupFilesDir
        } else null
        return noBackup ?: ctx.filesDir
    }

    private fun setupReleaseHealth() {
        try {
            val ctx = context ?: return
            val cfg = config ?: return
            val c = client ?: return
            val health = ReleaseHealth(
                store = ReleaseHealthFileStore { storageDirectory(ctx) },
                send = { json -> c.postSessions(json) },
                platform = "android",
                environment = cfg.environment,
                release = { cfg.release ?: DeviceInfo.getAppVersion(ctx) ?: "" },
                userId = { userId },
                nativeCrashCheck = { since -> lastExitCrashed(ctx, since) },
                isMainProcess = { isMainProcess(ctx) }
            )
            releaseHealth = health
            health.start()
        } catch (t: Throwable) {
            AbrovaTraceLogger.error("Release health setup failed: ${t.message}")
        }
    }

    /**
     * Whether the app's main process last ended in a crash (Java or native)
     * after [sinceMs]. Android 11+ keeps the exit reasons; older versions
     * answer false. An ANR or a kill by the user or the system is not a crash.
     */
    private fun lastExitCrashed(ctx: Context, sinceMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val last = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 10)
                .filter { it.processName == ctx.packageName }
                .maxByOrNull { it.timestamp } ?: return false
            last.timestamp >= sinceMs &&
                (last.reason == ApplicationExitInfo.REASON_CRASH || last.reason == ApplicationExitInfo.REASON_CRASH_NATIVE)
        } catch (t: Throwable) {
            false
        }
    }

    /** True in the app's main process (sessions are counted there only). */
    private fun isMainProcess(ctx: Context): Boolean {
        return try {
            val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                java.io.File("/proc/self/cmdline").readText().trimEnd('\u0000', ' ', '\n')
            }
            name.isNullOrEmpty() || name == ctx.packageName
        } catch (t: Throwable) {
            true
        }
    }

    private fun setupNativeCrashReporting() {
        val ctx = context ?: return
        val cfg = config ?: return
        val c = client ?: return

        val reporter = NativeCrashReporter(ctx, handledCrashMarkers)
        nativeCrashReporter = reporter

        // Drain and dispatch on a background thread. Synchronous OkHttp on the
        // main thread would trigger NetworkOnMainThreadException, and the
        // ApplicationExitInfo query itself is cheap but the send is not.
        //
        // The whole body is wrapped in try/catch(Throwable) — the crash
        // reporter must never itself crash the host app. Any unexpected
        // failure (parser bug, OkHttp init failure, NoSuchMethodError from
        // a classloader collision, etc.) is swallowed here.
        Thread({
            try {
                val pending = reporter.drainPendingCrashReports(
                    environment = cfg.environment,
                    releaseVersion = cfg.release ?: DeviceInfo.getAppVersion(ctx),
                    userAgent = userAgent
                )
                for (item in pending) {
                    AbrovaTraceLogger.info(
                        "Sending native crash from previous session " +
                            "(reason=${item.error.extra["exit_reason"]}, ts=${item.timestamp})"
                    )
                    val sent = c.sendErrorSync(item.error)
                    if (sent) {
                        // Only advance the watermark on success. A failed send is
                        // retried on the next launch instead of being silently lost.
                        reporter.markSent(item.timestamp)
                    } else {
                        // Stop advancing so older-then-current records still retry
                        // next time; a transient network failure shouldn't purge
                        // the backlog.
                        AbrovaTraceLogger.warn(
                            "Native crash send failed (ts=${item.timestamp}); will retry next launch"
                        )
                        break
                    }
                }
            } catch (t: Throwable) {
                AbrovaTraceLogger.error(
                    "NativeCrashDrain failed (swallowed to protect host app): ${t.javaClass.simpleName}: ${t.message}",
                    t
                )
            }
        }, "AbrovaTrace-NativeCrashDrain").apply {
            isDaemon = true
            start()
        }
    }

    private var uncaughtHandlerInstalled = false

    private fun setupUncaughtExceptionHandler() {
        uncaughtHandlerInstalled = true
        originalExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // The app is going down: the previous handler may keep the main
            // thread busy for as long as the system's crash dialog is open,
            // and that is not a hang to report.
            try {
                anrWatchdog?.stop()
            } catch (_: Throwable) {
            }

            // The session crashed. A small disk write, done first so it is
            // kept even when the error report below takes its full time.
            try {
                releaseHealth?.markCrashed()
            } catch (_: Throwable) {
            }

            // Whatever happens here, the previous handler runs afterwards:
            // the SDK must never change how the app crashes.
            try {
                reportUncaughtException(thread, throwable)
            } catch (t: Throwable) {
                try {
                    AbrovaTraceLogger.error("Failed to report crash: ${t.message}")
                } catch (_: Throwable) {
                }
            }

            // Call original handler
            originalExceptionHandler?.uncaughtException(thread, throwable)
        }

        AbrovaTraceLogger.debug("Uncaught exception handler installed")
    }

    /**
     * Runs on the crashing thread, which is often the main thread. The
     * report is sent from a helper thread while this one waits a bounded
     * time; a report that was not accepted in that time is stored for the
     * next launch (when offline storage is enabled).
     */
    private fun reportUncaughtException(thread: Thread, throwable: Throwable) {
        AbrovaTraceLogger.error("Uncaught exception in thread ${thread.name}", throwable)

        val cfg = config ?: return
        // Turned off after the handler was installed (see reconfigure): the crash is not reported.
        if (!cfg.enabled || !cfg.captureUncaughtExceptions) return
        val c = client ?: return
        val error = AbrovaTraceError.fromThrowable(
            throwable = throwable,
            environment = cfg.environment,
            releaseVersion = cfg.release ?: DeviceInfo.getAppVersion(context!!),
            userAgent = userAgent,
            breadcrumbs = BreadcrumbService.getBreadcrumbs(),
            extra = extraContext + mapOf(
                "user_id" to userId,
                "session_id" to sessionId,
                "thread_name" to thread.name,
                "thread_id" to thread.id,
                "error_type" to "uncaught_exception",
                "device_info" to DeviceInfo.getDeviceInfo()
            ),
            tags = tags,
            url = currentActivityName?.let { "android://$it" }
        )

        val markers = handledCrashMarkers
        c.deliverCrashReport(
            error = error,
            onHandled = if (markers == null) null else {
                { markers.record(android.os.Process.myPid(), System.currentTimeMillis()) }
            }
        )
    }

    private fun setupAnrDetection() {
        val cfg = config ?: return
        watchForFirstFrame()
        anrWatchdog = ANRWatchdogService()

        anrWatchdog?.start(cfg.anrTimeoutMs, { firstFrameDrawn.get() }) { stackTrace, blockedMs ->
            AbrovaTraceLogger.warn("ANR detected, sending report...")
            // The configuration in use now (it may have been replaced since the watchdog started).
            val now = config ?: cfg

            val error = AbrovaTraceError.anr(
                stackTrace = stackTrace,
                environment = now.environment,
                releaseVersion = now.release ?: DeviceInfo.getAppVersion(context!!),
                userAgent = userAgent,
                anrDurationMs = blockedMs
            ).let {
                it.copy(
                    breadcrumbs = BreadcrumbService.getBreadcrumbs().map { b -> b.toMap() },
                    extra = extraContext + mapOf(
                        "user_id" to userId,
                        "session_id" to sessionId,
                        "device_info" to DeviceInfo.getDeviceInfo()
                    ) + it.extra,
                    tags = tags,
                    url = currentActivityName?.let { a -> "android://$a" }
                )
            }

            client?.sendError(error)
        }

        AbrovaTraceLogger.debug("ANR watchdog started")
    }

    /**
     * Notes the first frame the app draws after a screen of it came up (a resumed activity). Until then the app is
     * starting: it has no screen to freeze, and loading it (seconds in a debug build, or on a slow phone) is not an
     * ANR. Works when the SDK starts before the first screen and when it starts later.
     */
    private fun watchForFirstFrame() {
        if (!firstFrameWatch.compareAndSet(false, true)) return
        val main = Handler(Looper.getMainLooper())
        val onScreen = {
            if (!firstFrameDrawn.get()) {
                try {
                    Choreographer.getInstance().postFrameCallback {
                        if (firstFrameDrawn.compareAndSet(false, true)) AbrovaTraceLogger.debug("First frame drawn: ANR watch on")
                    }
                } catch (e: Throwable) {
                    firstFrameDrawn.set(true)
                }
            }
        }
        val app = context as? Application
        app?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                app.unregisterActivityLifecycleCallbacks(this)
                onScreen()
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        // Started while a screen is already showing: the callback above comes only with the next screen.
        main.post {
            try {
                val lifecycle = ProcessLifecycleOwner.get().lifecycle
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) onScreen()
            } catch (e: Throwable) {
                if (app == null) firstFrameDrawn.set(true)
            }
        }
        // Without an Application context there is no way to see screens: watch from now on, as before.
        if (app == null) main.post { onScreen() }
    }

    private fun setupLifecycleCallbacks() {
        val ctx = context ?: return

        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : LifecycleEventObserver {
                override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                    when (event) {
                        Lifecycle.Event.ON_START -> {
                            BreadcrumbService.addSystem("App entered foreground")
                            releaseHealth?.onForeground()
                        }
                        Lifecycle.Event.ON_STOP -> {
                            BreadcrumbService.addSystem("App entered background")
                            releaseHealth?.onBackground()
                        }
                        else -> {}
                    }
                }
            })
        } catch (e: Exception) {
            AbrovaTraceLogger.error("Failed to setup lifecycle observer: ${e.message}")
        }

        // Track activity lifecycle
        if (ctx is Application) {
            ctx.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                private var currentActivity: String? = null

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    val activityName = activity.javaClass.simpleName
                    BreadcrumbService.addNavigation(currentActivity, activityName)
                    currentActivity = activityName
                    currentActivityName = activityName
                }

                override fun onActivityStarted(activity: Activity) {}

                override fun onActivityResumed(activity: Activity) {
                    val activityName = activity.javaClass.simpleName
                    if (currentActivity != activityName) {
                        BreadcrumbService.addNavigation(currentActivity, activityName)
                        currentActivity = activityName
                        currentActivityName = activityName
                    }
                }

                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }

        AbrovaTraceLogger.debug("Lifecycle callbacks registered")
    }
}
