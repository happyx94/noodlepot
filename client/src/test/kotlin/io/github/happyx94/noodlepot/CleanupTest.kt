package io.github.happyx94.noodlepot

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Cleanup after run() ends early, against a fake server without a websocket. */
class CleanupTest {
    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.close()
    }

    private val workflow = Workflow.parse(
        """{"1":{"class_type":"EmptyImage","inputs":{"width":8,"height":8,"batch_size":1,"color":0}},
           "2":{"class_type":"SaveImage","inputs":{"images":["1",0],"filename_prefix":"t"}}}""",
    )

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private val running = """{"queue_running":[[1,"p1",{},{},[]]],"queue_pending":[]}"""
    private val empty = """{"queue_running":[],"queue_pending":[]}"""

    /**
     * No websocket. [prompt] answers the queue request. Until cleanup's delete arrives, GET /queue lists the
     * prompt as running; after it, [queue] answers given how many GETs came since. [version] is the server's
     * comfyui_version (null for a server without /system_stats). [hangSeconds] delays queue, interrupt and
     * version answers that long.
     */
    private inner class Fake(
        val prompt: () -> MockResponse = { json("""{"prompt_id":"p1","number":1,"node_errors":{}}""") },
        val queue: (Int) -> String = { running },
        val version: String? = "0.50.0",
        val hangSeconds: Long = 0,
    ) : Dispatcher() {
        val calls = CopyOnWriteArrayList<String>()
        private val sinceDelete = AtomicInteger(-1)

        fun count(call: String) = calls.count { it == call }

        override fun dispatch(request: RecordedRequest): MockResponse {
            // Like any tagged ComfyUI, answer core routes with or without the /api prefix. The jobs cancel route
            // isn't here, so these tests cover servers older than 0.26.0.
            val path = request.url.encodedPath.removePrefix("/api")
            val call = "${request.method} $path"
            calls.add(call)
            val slow = { r: MockResponse ->
                if (hangSeconds > 0) r.newBuilder().headersDelay(hangSeconds, TimeUnit.SECONDS).build() else r
            }
            return when (call) {
                "GET /ws" -> MockResponse.Builder().code(404).build()
                "POST /prompt" -> prompt()
                "GET /history/p1" -> json("{}")
                "GET /queue" -> {
                    val n = sinceDelete.get()
                    slow(json(if (n < 0) running else queue(sinceDelete.getAndIncrement())))
                }
                "POST /queue" -> {
                    sinceDelete.compareAndSet(-1, 0)
                    slow(MockResponse.Builder().build())
                }
                "POST /interrupt" -> slow(MockResponse.Builder().build())
                "GET /system_stats" ->
                    if (version == null) MockResponse.Builder().code(404).build()
                    else slow(json("""{"system":{"comfyui_version":"$version"},"devices":[]}"""))
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    private fun client() = ComfyUiClient(server.url("/").toString()).also {
        it.timings = CleanupTimings(call = 1.seconds, budget = 2.seconds, settle = 100.milliseconds, interruptRetry = 50.milliseconds)
    }

    /** Starts a run and gives up on it after [after], which triggers the cleanup. */
    private fun cancelRun(c: ComfyUiClient, after: kotlin.time.Duration = 300.milliseconds) = runBlocking {
        // A long poll interval keeps the run's own /queue checks (every fifth history poll) out of the window,
        // so they can't land among cleanup's.
        assertNull(withTimeoutOrNull(after) { c.run(workflow, promptId = "p1", pollInterval = 1.seconds) })
    }

    @Test
    fun resendsInterruptWhileRunningOnNewServers() {
        // Listed as running for the cleanup check and two resend checks, then gone.
        val fake = Fake(queue = { n -> if (n < 3) running else empty }, version = "0.3.57")
        server.dispatcher = fake
        cancelRun(client())
        assertEquals(1, fake.count("POST /queue"))
        assertEquals(3, fake.count("POST /interrupt"), fake.calls.toString())
    }

    @Test
    fun oldServersGetOneInterrupt() {
        for (version in listOf("0.3.56", null)) {
            val fake = Fake(queue = { running }, version = version)
            server.dispatcher = fake
            cancelRun(client())
            assertEquals(1, fake.count("POST /interrupt"), "version $version: ${fake.calls}")
        }
    }

    @Test
    fun noInterruptWhenThePromptIsNotRunning() {
        // Pending (or already gone): deleting it is enough, and an interrupt could stop someone else's job on
        // servers that ignore prompt_id.
        val fake = Fake(queue = { empty })
        server.dispatcher = fake
        cancelRun(client())
        assertEquals(1, fake.count("POST /queue"))
        assertEquals(0, fake.count("POST /interrupt"), fake.calls.toString())
    }

    @Test
    fun serverWithoutVersionIsAskedOnce() {
        val fake = Fake(queue = { n -> if (n % 2 == 0) running else empty }, version = null)
        server.dispatcher = fake
        val c = client()
        cancelRun(c)
        cancelRun(c)
        assertEquals(1, fake.count("GET /system_stats"), fake.calls.toString())
    }

    @Test
    fun timedOutQueueRequestGetsTwoPasses() {
        val fake = Fake(prompt = { MockResponse.Builder().code(408).build() }, queue = { empty })
        server.dispatcher = fake
        assertThrows<ComfyUiException> { runBlocking { client().run(workflow, promptId = "p1") } }
        assertEquals(2, fake.count("POST /queue"), fake.calls.toString())
    }

    @Test
    fun versionIsAskedOnce() {
        val fake = Fake(queue = { n -> if (n % 2 == 0) running else empty })
        server.dispatcher = fake
        val c = client()
        cancelRun(c)
        cancelRun(c)
        assertEquals(1, fake.count("GET /system_stats"), fake.calls.toString())
    }

    @Test
    fun cleanupStopsAtItsBudgetWhenTheServerHangs() {
        // A lost queue answer means two passes, each a 100ms settle plus a delete and a queue check that each
        // hang until their 400ms limit: 1.8s without the 700ms budget.
        val fake = Fake(prompt = { MockResponse.Builder().code(502).build() }, queue = { running }, hangSeconds = 3)
        server.dispatcher = fake
        val c = ComfyUiClient(server.url("/").toString()).also {
            it.timings = CleanupTimings(call = 400.milliseconds, budget = 700.milliseconds, settle = 100.milliseconds, interruptRetry = 50.milliseconds)
        }
        val start = TimeSource.Monotonic.markNow()
        assertThrows<ComfyUiException> { runBlocking { c.run(workflow, promptId = "p1") } }
        val took = start.elapsedNow()
        assertTrue(took < 1300.milliseconds, "run took $took")
        assertEquals(1, fake.count("POST /queue"), fake.calls.toString())
    }

    @Test
    fun lostQueueAnswerGetsTwoPasses() {
        val fake = Fake(prompt = { MockResponse.Builder().code(502).body("bad gateway").build() }, queue = { empty })
        server.dispatcher = fake
        val e = assertThrows<ComfyUiException> { runBlocking { client().run(workflow, promptId = "p1") } }
        assertEquals(502, e.statusCode)
        assertEquals(2, fake.count("POST /queue"), fake.calls.toString())
        assertEquals(2, fake.count("GET /queue"))
    }

    @Test
    fun turnedAwayQueueRequestGetsOneQuickPass() {
        val fake = Fake(prompt = { MockResponse.Builder().code(403).body("<html>login</html>").build() }, queue = { empty })
        server.dispatcher = fake
        // A long settle, to show it isn't waited for.
        val c = ComfyUiClient(server.url("/").toString()).also {
            it.timings = CleanupTimings(call = 1.seconds, budget = 10.seconds, settle = 3.seconds, interruptRetry = 50.milliseconds)
        }
        val start = TimeSource.Monotonic.markNow()
        val e = assertThrows<ComfyUiException> { runBlocking { c.run(workflow, promptId = "p1") } }
        val took = start.elapsedNow()
        assertEquals(403, e.statusCode)
        assertEquals(1, fake.count("POST /queue"), fake.calls.toString())
        assertTrue(took < 2.seconds, "took $took")
    }

    @Test
    fun rejectedPromptNeedsNoCleanup() {
        val fake = Fake(prompt = { json("""{"error":{"type":"invalid_prompt","message":"bad"},"node_errors":{}}""", 400) })
        server.dispatcher = fake
        assertThrows<PromptRejectedException> { runBlocking { client().run(workflow, promptId = "p1") } }
        assertEquals(0, fake.count("POST /queue"), fake.calls.toString())
    }

    @Test
    fun versionCompare() {
        val min = intArrayOf(0, 3, 57)
        for (v in listOf("0.3.57", "0.3.58", "0.4.0", "1.0", "v0.50.0", "0.3.60-rc1", " 0.50.0 ")) {
            assertTrue(versionAtLeast(v, min), v)
        }
        for (v in listOf("0.3.56", "0.2.99", "", "1", "abc", "x.3.57", null)) {
            assertFalse(versionAtLeast(v, min), v.toString())
        }
    }
}
