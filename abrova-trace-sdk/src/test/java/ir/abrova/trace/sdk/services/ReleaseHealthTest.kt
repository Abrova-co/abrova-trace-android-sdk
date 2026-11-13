package ir.abrova.trace.sdk.services

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

class ReleaseHealthTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** Fake server: records each request body, answers [code] or fails like a dead network. */
    private class Server {
        var code: Int = 202
        var offline = false
        val requests = mutableListOf<List<JsonObject>>()

        fun send(json: String): Int {
            if (offline) throw IOException("offline")
            requests += JsonParser.parseString(json).asJsonObject.getAsJsonArray("sessions").map { it.asJsonObject }
            return code
        }

        val reports: List<JsonObject> get() = requests.flatten()
        fun statuses() = reports.map { it.get("sid").asString to it.get("status").asString }
    }

    /** Runs jobs when told to, so a test sees what happens before the background work. */
    private class ManualExecutor : Executor {
        val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { jobs.addLast(command) }
        fun runAll() { while (jobs.isNotEmpty()) jobs.removeFirst().run() }
    }

    private var now = 1_800_000_000_000L
    private var user: String? = null

    private fun store() = ReleaseHealthFileStore { temp.root }
    private fun stateFile() = File(temp.root, ReleaseHealthFileStore.FILE_NAME)
    private fun storedQueue() = JsonParser.parseString(stateFile().readText()).asJsonObject.getAsJsonArray("queue")

    private fun health(
        server: Server,
        crashCheck: ((Long) -> Boolean)? = null,
        executor: Executor = Executor { it.run() },
        release: String = "1.0.0"
    ) = ReleaseHealth(
        store = store(),
        send = server::send,
        platform = "android",
        environment = "production",
        release = { release },
        userId = { user },
        nativeCrashCheck = crashCheck,
        clock = { now },
        executor = executor
    )

    private val hex32 = Regex("^[0-9a-f]{32}$")

    @Test
    fun `first launch reports one ok session`() {
        val server = Server()
        val h = health(server)
        h.start()

        assertEquals(1, server.requests.size)
        val r = server.reports.single()
        assertEquals("ok", r.get("status").asString)
        assertEquals(h.sessionId, r.get("sid").asString)
        assertTrue(hex32.matches(r.get("sid").asString))
        assertTrue(hex32.matches(r.get("did").asString))
        assertEquals("1.0.0", r.get("release").asString)
        assertEquals("production", r.get("environment").asString)
        assertEquals("android", r.get("platform").asString)
        assertEquals(ReleaseHealth.iso(now), r.get("started").asString)
        assertTrue(r.get("started").asString.endsWith("Z"))
        assertFalse(r.has("userId"))
        assertEquals(0, storedQueue().size())
    }

    @Test
    fun `install id stays the same across launches, session id changes`() {
        val server = Server()
        val first = health(server).apply { start() }
        val second = health(server).apply { start() }

        val (a, b) = server.reports
        assertEquals(a.get("did").asString, b.get("did").asString)
        assertNotEquals(first.sessionId, second.sessionId)
    }

    @Test
    fun `user id is sent when the app set one`() {
        user = "user-42"
        val server = Server()
        health(server).start()
        assertEquals("user-42", server.reports.single().get("userId").asString)
    }

    @Test
    fun `uncaught crash is reported once`() {
        val server = Server()
        val h = health(server)
        h.start()
        h.markCrashed()
        h.markCrashed()

        val sid = h.sessionId!!
        assertEquals(listOf(sid to "ok", sid to "crashed"), server.statuses())
    }

    @Test
    fun `crash stored before the process dies is sent at next launch and not checked again`() {
        val server = Server()
        val h = health(server)
        h.start()
        server.offline = true
        h.markCrashed()
        val crashedSid = h.sessionId!!
        assertEquals(1, storedQueue().size())

        server.offline = false
        var checked = false
        health(server, crashCheck = { checked = true; true }).start()

        assertFalse("previous session already crashed: no exit check", checked)
        val crashed = server.statuses().filter { it.second == "crashed" }
        assertEquals(listOf(crashedSid to "crashed"), crashed)
    }

    @Test
    fun `crash before the background start ran still counts the new session`() {
        val server = Server()
        val exec = ManualExecutor()
        val h = health(server, executor = exec)
        h.start()
        h.markCrashed() // the start job has not run yet
        exec.runAll()

        val sid = h.sessionId!!
        assertEquals(listOf(sid to "ok", sid to "crashed"), server.statuses())
    }

    @Test
    fun `previous launch native crash is reported as crashed`() {
        val server = Server()
        val first = health(server)
        first.start()
        val firstStarted = now
        val previousSid = first.sessionId!!

        now += 60_000
        var since = -1L
        val second = health(server, crashCheck = { since = it; true })
        second.start()

        assertEquals(firstStarted, since)
        assertEquals(
            listOf(previousSid to "ok", previousSid to "crashed", second.sessionId!! to "ok"),
            server.statuses()
        )
    }

    @Test
    fun `previous crash keeps the previous release`() {
        val server = Server()
        health(server, release = "1.0.0").start()
        health(server, crashCheck = { true }, release = "1.1.0").start()

        val crashed = server.reports.single { it.get("status").asString == "crashed" }
        assertEquals("1.0.0", crashed.get("release").asString)
        assertEquals("1.1.0", server.reports.last().get("release").asString)
    }

    @Test
    fun `clean exit of the previous launch is not a crash`() {
        val server = Server()
        health(server).start()
        health(server, crashCheck = { false }).start()
        assertTrue(server.statuses().none { it.second == "crashed" })
    }

    @Test
    fun `30 minutes in the background starts a new session`() {
        val server = Server()
        val h = health(server)
        h.start()
        val first = h.sessionId

        h.onBackground()
        now += ReleaseHealth.BACKGROUND_TIMEOUT_MS
        h.onForeground()

        assertNotEquals(first, h.sessionId)
        assertEquals(listOf(first!! to "ok", h.sessionId!! to "ok"), server.statuses())
    }

    @Test
    fun `short background keeps the session`() {
        val server = Server()
        val h = health(server)
        h.start()
        val first = h.sessionId

        h.onBackground()
        now += ReleaseHealth.BACKGROUND_TIMEOUT_MS - 1
        h.onForeground()
        h.onForeground() // a foreground without a background before it changes nothing

        assertEquals(first, h.sessionId)
        assertEquals(1, server.reports.size)
    }

    @Test
    fun `offline reports are kept and sent later`() {
        val server = Server()
        server.offline = true
        val h = health(server)
        h.start()
        assertEquals(1, storedQueue().size())

        // Still offline on the next launch: both kept.
        health(server).start()
        assertEquals(2, storedQueue().size())

        server.offline = false
        health(server).start()
        assertEquals(1, server.requests.size)
        assertEquals(3, server.requests.single().size)
        assertEquals(0, storedQueue().size())
    }

    @Test
    fun `server errors and 404 keep the reports`() {
        for (code in listOf(500, 503, 404, 429)) {
            stateFile().delete()
            val server = Server().apply { this.code = code }
            health(server).start()
            assertEquals("HTTP $code", 1, storedQueue().size())
        }
    }

    @Test
    fun `refused reports are dropped`() {
        for (code in listOf(400, 401, 403, 413)) {
            stateFile().delete()
            val server = Server().apply { this.code = code }
            health(server).start()
            assertEquals("HTTP $code", 0, storedQueue().size())
        }
    }

    @Test
    fun `queue keeps at most 50, oldest dropped`() {
        val server = Server()
        server.offline = true
        val h = health(server)
        h.start()
        val sids = mutableListOf(h.sessionId!!)
        repeat(59) {
            h.onBackground()
            now += ReleaseHealth.BACKGROUND_TIMEOUT_MS
            h.onForeground()
            sids += h.sessionId!!
        }

        val queue = storedQueue()
        assertEquals(ReleaseHealth.MAX_QUEUED, queue.size())
        assertEquals(sids.takeLast(50), queue.map { it.asJsonObject.get("sid").asString })

        server.offline = false
        h.onForeground()
        assertEquals(50, server.requests.single().size)
    }

    @Test
    fun `corrupt state starts fresh`() {
        stateFile().writeText("{not json")
        val server = Server()
        val h = health(server)
        h.start()

        assertEquals(listOf(h.sessionId!! to "ok"), server.statuses())
        assertTrue(hex32.matches(server.reports.single().get("did").asString))
    }

    @Test
    fun `invalid stored entries are dropped`() {
        stateFile().writeText(
            """{"did":"NOT-HEX","current":{"sid":"x"},"queue":[{"sid":"short"},42,{"sid":"0123456789abcdef0123456789abcdef","did":"0123456789abcdef0123456789abcdef","status":"weird","started":"2026-01-01T00:00:00.000Z"}]}"""
        )
        val server = Server()
        val h = health(server, crashCheck = { fail("no valid previous session"); true })
        h.start()

        val r = server.reports.single()
        assertEquals(h.sessionId, r.get("sid").asString)
        assertTrue(hex32.matches(r.get("did").asString))
    }

    @Test
    fun `nothing is reported in another process`() {
        val server = Server()
        val h = ReleaseHealth(
            store = store(), send = server::send, platform = "android", environment = "production",
            release = { "1.0.0" }, userId = { null }, clock = { now }, executor = Executor { it.run() },
            isMainProcess = { false }
        )
        h.start()
        h.markCrashed()
        assertNull(h.sessionId)
        assertTrue(server.requests.isEmpty())
        assertFalse(stateFile().exists())
    }

    @Test
    fun `a failing store or transport never throws`() {
        val broken = object : ReleaseHealth.Store {
            override fun read(): String? = throw IOException("disk")
            override fun write(json: String): Boolean = throw IOException("disk")
        }
        val h = ReleaseHealth(
            store = broken, send = { throw IllegalStateException("boom") }, platform = "android",
            environment = "production", release = { throw RuntimeException("no version") }, userId = { null },
            clock = { now }, executor = Executor { it.run() }
        )
        h.start()
        h.markCrashed()
        h.onBackground()
        h.onForeground()
        assertNotNull(h.sessionId)
    }

    @Test
    fun `state file is replaced atomically, no temp file left`() {
        val server = Server()
        health(server).start()
        assertTrue(stateFile().exists())
        assertFalse(File(temp.root, ReleaseHealthFileStore.FILE_NAME + ".tmp").exists())
    }
}
