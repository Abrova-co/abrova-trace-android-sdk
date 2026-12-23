package ir.abrova.trace.sdk.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class ANRWatchdogTest {

    private val reports = CopyOnWriteArrayList<Long>()
    private val pendingPing = AtomicReference<Runnable?>(null)

    @Volatile
    private var mainThreadResponds = true

    // The app has drawn its first frame / a debugger is attached.
    @Volatile
    private var firstFrameDrawn = true

    @Volatile
    private var debuggerAttached = false
    private var watchdog: ANRWatchdog? = null

    /** A watchdog whose "main thread" answers pings only while [mainThreadResponds]. */
    private fun start(timeoutMs: Long = 40L): ANRWatchdog {
        val test = Thread.currentThread()
        return ANRWatchdog(
            timeoutMs = timeoutMs,
            recoveryPollMs = 5L,
            postToMain = { ping -> if (mainThreadResponds) ping.run() else pendingPing.set(ping) },
            now = { System.nanoTime() / 1_000_000 },
            mainThread = { test },
            isWatching = { firstFrameDrawn && !debuggerAttached },
            onAnrDetected = { _, blockedMs -> reports.add(blockedMs) }
        ).also {
            watchdog = it
            it.start()
        }
    }

    /** The main thread comes back and runs what was waiting for it. */
    private fun recover() {
        mainThreadResponds = true
        pendingPing.getAndSet(null)?.run()
    }

    @After
    fun tearDown() {
        watchdog?.shutdown()
        watchdog?.join(1000)
    }

    @Test
    fun `a responsive main thread is never reported`() {
        start()
        Thread.sleep(300)
        assertEquals(0, reports.size)
    }

    @Test
    fun `one long hang is one report`() {
        mainThreadResponds = false
        start()
        Thread.sleep(500) // more than ten timeouts

        assertEquals(1, reports.size)
        assertTrue("blocked for ${reports[0]}ms", reports[0] >= 40L)
    }

    @Test
    fun `a second hang after the main thread recovered is reported again`() {
        mainThreadResponds = false
        start()
        Thread.sleep(200)
        assertEquals(1, reports.size)

        recover()
        Thread.sleep(200)
        assertEquals(1, reports.size)

        mainThreadResponds = false
        Thread.sleep(300)
        assertEquals(2, reports.size)
    }

    @Test
    fun `a long block before the first frame is not reported, the same block after it is`() {
        // Starting: loading the app holds the main thread longer than the timeout.
        firstFrameDrawn = false
        mainThreadResponds = false
        start()
        Thread.sleep(300)
        assertEquals("loading before the first frame is not a freeze", 0, reports.size)

        // Loading ends, the first frame is drawn.
        recover()
        firstFrameDrawn = true
        Thread.sleep(100)
        assertEquals(0, reports.size)

        // The same block once the app is on screen is a freeze.
        mainThreadResponds = false
        Thread.sleep(300)
        assertEquals(1, reports.size)
    }

    @Test
    fun `nothing is reported while a debugger is attached`() {
        debuggerAttached = true
        mainThreadResponds = false
        start()
        Thread.sleep(300)
        assertEquals(0, reports.size)

        recover()
        debuggerAttached = false
        Thread.sleep(100)
        mainThreadResponds = false
        Thread.sleep(300)
        assertEquals(1, reports.size)
    }

    @Test
    fun `a hang that a debugger stopped while it was watched is not reported`() {
        mainThreadResponds = false
        start(timeoutMs = 200L)
        Thread.sleep(50)
        debuggerAttached = true // breakpoint hit during the wait
        Thread.sleep(400)
        assertEquals(0, reports.size)
    }
}
