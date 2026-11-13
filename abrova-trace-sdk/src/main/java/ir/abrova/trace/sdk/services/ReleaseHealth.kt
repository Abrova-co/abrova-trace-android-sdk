package ir.abrova.trace.sdk.services

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import ir.abrova.trace.sdk.utils.AbrovaTraceLogger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Release health: one session per process start, and a new one when the app
 * comes back after [backgroundTimeoutMs] or more in the background. Each
 * session is reported once as `ok` when it starts and once more as `crashed`
 * when it crashed: an uncaught exception at once (stored before the process
 * dies), a native crash at the next launch. The server counts every session
 * and crash once, so a report may be sent again.
 *
 * Sends only a random install id (made on the device, never a device id), a
 * random session id, the start time, the release, the environment, the
 * platform and the user id the app set. Reports that could not be sent are
 * kept (at most [MAX_QUEUED], oldest dropped) and sent later.
 *
 * Threading: [start], [onForeground] and [onBackground] may be called on the
 * main thread and never touch the disk or the network there. [markCrashed]
 * runs on the crashing thread and writes the state synchronously. All other
 * work runs on [executor]. No method throws.
 */
internal class ReleaseHealth(
    private val store: Store,
    private val send: (String) -> Int,
    private val platform: String,
    private val environment: String,
    private val release: () -> String,
    private val userId: () -> String?,
    private val nativeCrashCheck: ((Long) -> Boolean)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val executor: Executor = defaultExecutor(),
    private val backgroundTimeoutMs: Long = BACKGROUND_TIMEOUT_MS,
    private val isMainProcess: () -> Boolean = { true }
) {

    /** Where the state is kept between launches. Writes must be atomic. */
    interface Store {
        fun read(): String?
        fun write(json: String): Boolean
    }

    private class Session(
        val sid: String,
        val started: String,
        val startedMs: Long,
        val release: String,
        val environment: String,
        val platform: String,
        var crashed: Boolean
    )

    private class Pending(val sid: String, val startedMs: Long)

    private val gson = Gson()
    private val lock = Any()
    private val startCalled = AtomicBoolean(false)
    private val pending = AtomicReference<Pending?>(null)
    private val flushing = AtomicBoolean(false)

    @Volatile
    private var backgroundSince: Long = -1L

    // Guarded by lock.
    private var started = false
    private var disabled = false
    private var installId: String? = null
    private var current: Session? = null
    private val queue = ArrayList<Map<String, Any>>()

    /** The current session's id, null before [start] (or in a process that does not report sessions). */
    @Volatile
    var sessionId: String? = null
        private set

    /** Starts the first session of this process. Also reports the previous one as crashed when it was. */
    fun start() {
        if (!startCalled.compareAndSet(false, true)) return
        val p = Pending(newId(), clock())
        pending.set(p)
        sessionId = p.sid
        post {
            synchronized(lock) { catchUp() }
            flush()
        }
    }

    /** An uncaught exception: the current session crashed. Stores it before returning; reported once. */
    fun markCrashed() {
        try {
            synchronized(lock) {
                catchUp()
                val s = current ?: return
                if (s.crashed) return
                s.crashed = true
                enqueue(s, STATUS_CRASHED)
                save()
            }
            // A quick try; whatever is not sent before the process dies goes next launch.
            post { flush() }
        } catch (t: Throwable) {
            safeLog { "Release health: crash not recorded (${t.message})" }
        }
    }

    /** The app went to the background. */
    fun onBackground() {
        backgroundSince = clock()
    }

    /** The app came back: a new session after [backgroundTimeoutMs] away; waiting reports are sent. */
    fun onForeground() {
        try {
            val since = backgroundSince
            backgroundSince = -1L
            val now = clock()
            if (startCalled.get() && since >= 0 && now - since >= backgroundTimeoutMs) {
                val p = Pending(newId(), now)
                pending.set(p)
                sessionId = p.sid
                post {
                    synchronized(lock) { catchUp() }
                    flush()
                }
            } else {
                post { flush() }
            }
        } catch (t: Throwable) {
            safeLog { "Release health: resume failed (${t.message})" }
        }
    }

    /**
     * Sends the waiting reports in one request. Kept on a network error or
     * a 5xx/404 (and any other answer that may change), dropped when the
     * server took them or refused them for good. Blocking; executor only.
     */
    fun flush() {
        if (!flushing.compareAndSet(false, true)) return
        try {
            val batch = synchronized(lock) {
                if (disabled || !started || queue.isEmpty()) return
                ArrayList(queue.take(MAX_PER_REQUEST))
            }
            val code = try {
                send(gson.toJson(mapOf("sessions" to batch)))
            } catch (e: IOException) {
                safeLog { "Release health: reports kept for later (${e.message})" }
                return
            }
            if (code in 200..299 || code in DROP_CODES) {
                synchronized(lock) {
                    queue.removeAll { r -> batch.any { b -> b["sid"] == r["sid"] && b["status"] == r["status"] } }
                    save()
                }
                if (code >= 300) AbrovaTraceLogger.warn("Release health reports refused (HTTP $code)")
            } else {
                safeLog { "Release health: server answered $code, reports kept" }
            }
        } catch (t: Throwable) {
            safeLog { "Release health: send failed (${t.message})" }
        } finally {
            flushing.set(false)
        }
    }

    /** Loads the state on first use and installs a session that was started but not stored yet. Holds lock. */
    private fun catchUp() {
        if (disabled) return
        if (!started) {
            if (!isMainProcess()) {
                // Another process of the app: the main process reports the sessions.
                disabled = true
                pending.set(null)
                sessionId = null
                return
            }
            started = true
            load()
            val previous = current
            val check = nativeCrashCheck
            if (previous != null && !previous.crashed && check != null) {
                try {
                    if (check(previous.startedMs)) {
                        previous.crashed = true
                        enqueue(previous, STATUS_CRASHED)
                    }
                } catch (t: Throwable) {
                    safeLog { "Release health: crash check failed (${t.message})" }
                }
            }
        }
        val p = pending.getAndSet(null)
        if (p != null) {
            val s = Session(
                sid = p.sid,
                started = iso(p.startedMs),
                startedMs = p.startedMs,
                release = try { release() } catch (_: Throwable) { "" },
                environment = environment,
                platform = platform,
                crashed = false
            )
            current = s
            enqueue(s, STATUS_OK)
        }
        save()
    }

    private fun enqueue(s: Session, status: String) {
        val report = LinkedHashMap<String, Any>()
        report["sid"] = s.sid
        report["did"] = installId ?: newId().also { installId = it }
        report["status"] = status
        report["started"] = s.started
        report["release"] = s.release
        report["environment"] = s.environment
        report["platform"] = s.platform
        val uid = try { userId() } catch (_: Throwable) { null }
        if (!uid.isNullOrEmpty()) report["userId"] = uid
        queue.add(report)
        while (queue.size > MAX_QUEUED) queue.removeAt(0)
    }

    private fun load() {
        try {
            val raw = store.read()
            if (!raw.isNullOrBlank()) {
                val data = JsonParser.parseString(raw).asJsonObject
                installId = data.str("did")?.takeIf { INSTALL_ID.matches(it) }
                current = data.get("current")?.takeIf { it.isJsonObject }?.asJsonObject?.let { parseSession(it) }
                data.get("queue")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { e ->
                    if (e.isJsonObject) parseReport(e.asJsonObject)?.let { queue.add(it) }
                }
                while (queue.size > MAX_QUEUED) queue.removeAt(0)
            }
        } catch (t: Throwable) {
            safeLog { "Release health: stored state unreadable, starting fresh (${t.message})" }
            current = null
            queue.clear()
        }
        if (installId == null) installId = newId()
    }

    private fun parseSession(o: JsonObject): Session? {
        val sid = o.str("sid")?.takeIf { ID.matches(it) } ?: return null
        val started = o.str("started") ?: return null
        val startedMs = o.get("startedMs")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
            ?: return null
        return Session(
            sid = sid,
            started = started,
            startedMs = startedMs,
            release = o.str("release") ?: "",
            environment = o.str("environment") ?: environment,
            platform = o.str("platform") ?: platform,
            crashed = o.get("crashed")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false
        )
    }

    private fun parseReport(o: JsonObject): Map<String, Any>? {
        val sid = o.str("sid")?.takeIf { ID.matches(it) } ?: return null
        val did = o.str("did")?.takeIf { ID.matches(it) } ?: return null
        val status = o.str("status")?.takeIf { it == STATUS_OK || it == STATUS_CRASHED } ?: return null
        val started = o.str("started") ?: return null
        val report = LinkedHashMap<String, Any>()
        report["sid"] = sid
        report["did"] = did
        report["status"] = status
        report["started"] = started
        report["release"] = o.str("release") ?: ""
        report["environment"] = o.str("environment") ?: environment
        report["platform"] = o.str("platform") ?: platform
        o.str("userId")?.takeIf { it.isNotEmpty() }?.let { report["userId"] = it }
        return report
    }

    private fun save() {
        try {
            val cur = current?.let {
                mapOf(
                    "sid" to it.sid,
                    "started" to it.started,
                    "startedMs" to it.startedMs,
                    "release" to it.release,
                    "environment" to it.environment,
                    "platform" to it.platform,
                    "crashed" to it.crashed
                )
            }
            val state = LinkedHashMap<String, Any?>()
            state["did"] = installId
            state["current"] = cur
            state["queue"] = queue
            if (!store.write(gson.toJson(state))) safeLog { "Release health: state not saved" }
        } catch (t: Throwable) {
            safeLog { "Release health: state not saved (${t.message})" }
        }
    }

    private fun post(job: () -> Unit) {
        try {
            executor.execute {
                try {
                    job()
                } catch (t: Throwable) {
                    safeLog { "Release health: ${t.message}" }
                }
            }
        } catch (t: Throwable) {
            safeLog { "Release health: could not schedule work (${t.message})" }
        }
    }

    private fun JsonObject.str(key: String): String? {
        val e = get(key) ?: return null
        return if (e.isJsonPrimitive && e.asJsonPrimitive.isString) e.asString else null
    }

    private inline fun safeLog(message: () -> String) {
        try {
            AbrovaTraceLogger.debug(message())
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val BACKGROUND_TIMEOUT_MS = 30 * 60 * 1000L
        const val MAX_QUEUED = 50
        const val MAX_PER_REQUEST = 100
        const val STATUS_OK = "ok"
        const val STATUS_CRASHED = "crashed"

        private val DROP_CODES = setOf(400, 401, 403, 413)
        private val ID = Regex("^[A-Za-z0-9_.:-]{8,64}$")
        private val INSTALL_ID = Regex("^[0-9a-f]{32}$")
        private val random = SecureRandom()

        /** 32 lowercase hex characters. */
        fun newId(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            val sb = StringBuilder(32)
            for (b in bytes) {
                val v = b.toInt() and 0xff
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
            }
            return sb.toString()
        }

        private val HEX = "0123456789abcdef".toCharArray()

        fun iso(ms: Long): String {
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            f.timeZone = TimeZone.getTimeZone("UTC")
            return f.format(Date(ms))
        }

        private fun defaultExecutor(): Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AbrovaTrace-ReleaseHealth").apply { isDaemon = true }
        }
    }
}

/**
 * The release health state in one small app-private JSON file. Written to a
 * temp file, synced, then renamed over the real one, so a write cut short
 * (the process dying) leaves the previous state. Blocking disk I/O.
 */
internal class ReleaseHealthFileStore(private val directoryProvider: () -> File?) : ReleaseHealth.Store {

    private val directory: File? by lazy {
        try {
            directoryProvider()
        } catch (t: Throwable) {
            null
        }
    }

    override fun read(): String? {
        val dir = directory ?: return null
        val file = File(dir, FILE_NAME)
        return if (file.exists()) file.readText(Charsets.UTF_8) else null
    }

    override fun write(json: String): Boolean {
        return try {
            val dir = directory ?: return false
            synchronized(MUTEX) {
                if (!dir.exists() && !dir.mkdirs() && !dir.exists()) return false
                val file = File(dir, FILE_NAME)
                val temp = File(dir, "$FILE_NAME.tmp")
                FileOutputStream(temp).use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                if (!temp.renameTo(file)) {
                    file.delete()
                    if (!temp.renameTo(file)) {
                        temp.delete()
                        return false
                    }
                }
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    companion object {
        const val FILE_NAME = "abrova_trace_release_health.json"
        private val MUTEX = Any()
    }
}
