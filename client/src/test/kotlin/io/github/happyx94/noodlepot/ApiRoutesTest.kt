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
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The /api routes, the fallback for servers that only know the old paths, and cancelPrompt. */
class ApiRoutesTest {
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

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun client() = ComfyUiClient(server.url("/").toString()).also {
        it.timings = CleanupTimings(call = 1.seconds, budget = 2.seconds, settle = 100.milliseconds, interruptRetry = 50.milliseconds)
    }

    private val uuid = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val stats = """{"system":{"comfyui_version":"0.50.0"},"devices":[]}"""
    private val emptyQueue = """{"queue_running":[],"queue_pending":[]}"""

    /**
     * A fake ComfyUI. [api] serves core routes under /api (and still the old paths, as current servers do);
     * without it only the old paths answer. [jobs] is the answer to POST /api/jobs/{id}/cancel: a code, or null
     * for a JSON cancelled body from [cancelled]. [queue] answers GET /queue given how many came before.
     */
    private inner class Fake(
        val api: Boolean = true,
        val jobs: Int? = null,
        val cancelled: Boolean = true,
        val version: String = "0.50.0",
        val queue: (Int) -> String = { emptyQueue },
        val cancelBody: String? = null,
    ) : Dispatcher() {
        val calls = CopyOnWriteArrayList<String>()
        private val queueGets = AtomicInteger(0)

        fun count(call: String) = calls.count { it == call }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val raw = request.url.encodedPath
            calls.add("${request.method} $raw")
            if (raw.startsWith("/api/jobs/") && raw.endsWith("/cancel") && request.method == "POST") {
                return when {
                    jobs != null -> MockResponse.Builder().code(jobs).build()
                    cancelBody != null -> json(cancelBody)
                    else -> json("""{"cancelled":$cancelled}""")
                }
            }
            val path = when {
                raw.startsWith("/api/") && api -> raw.removePrefix("/api")
                raw.startsWith("/api/") -> return MockResponse.Builder().code(404).build()
                else -> raw
            }
            if (request.method == "GET" && path.startsWith("/history/")) return json("{}")
            return when ("${request.method} $path") {
                "GET /system_stats" -> json("""{"system":{"comfyui_version":"$version"},"devices":[]}""")
                "GET /queue" -> json(queue(queueGets.getAndIncrement()))
                "POST /queue", "POST /interrupt" -> MockResponse.Builder().build()
                "GET /models" -> json("""["checkpoints"]""")
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    @Test
    fun coreCallsUseApiPrefix() = runBlocking {
        val fake = Fake()
        server.dispatcher = fake
        val c = client()
        c.systemStats()
        c.queue()
        c.modelFolders()
        assertEquals(listOf("GET /api/system_stats", "GET /api/queue", "GET /api/models"), fake.calls.toList())
        assertEquals("/api/view", c.viewUrl(FileRef("a.png", "", "output")).encodedPath)
    }

    @Test
    fun oldServerFallsBackOnceAndSticks() = runBlocking {
        val fake = Fake(api = false)
        server.dispatcher = fake
        val c = client()
        assertEquals(listOf("checkpoints"), c.modelFolders())
        assertEquals(listOf("checkpoints"), c.modelFolders())
        assertEquals(
            listOf("GET /api/models", "GET /api/system_stats", "GET /system_stats", "GET /models", "GET /models"),
            fake.calls.toList(),
        )
        assertEquals("/view", c.viewUrl(FileRef("a.png", "", "output")).encodedPath)
    }

    @Test
    fun genuine404OnCurrentServerIsNotRetried() = runBlocking {
        val fake = Fake()
        server.dispatcher = fake
        val c = client()
        val e = assertThrows<ComfyUiException> { runBlocking { c.objectInfo("Nope") } }
        assertEquals(404, e.statusCode)
        assertEquals(listOf("GET /api/object_info/Nope", "GET /api/system_stats"), fake.calls.toList())
        // Now known to be a current server: no more probes.
        assertThrows<ComfyUiException> { runBlocking { c.objectInfo("Nope") } }
        assertEquals(1, fake.count("GET /api/system_stats"))
        assertEquals(0, fake.count("GET /object_info/Nope"))
    }

    @Test
    fun cancelUsesJobsRoute() = runBlocking {
        val fake = Fake()
        server.dispatcher = fake
        assertTrue(client().cancelPrompt(uuid))
        assertEquals(listOf("POST /api/jobs/$uuid/cancel", "GET /api/queue"), fake.calls.toList())
    }

    @Test
    fun cancelResendsWhileStillRunning() = runBlocking {
        val running = """{"queue_running":[[1,"$uuid",{},{},[]]],"queue_pending":[]}"""
        val fake = Fake(queue = { n -> if (n < 2) running else emptyQueue })
        server.dispatcher = fake
        assertTrue(client().cancelPrompt(uuid))
        assertEquals(2, fake.count("POST /api/jobs/$uuid/cancel"), fake.calls.toString())
        assertEquals(3, fake.count("GET /api/queue"), fake.calls.toString())
        assertEquals(0, fake.count("POST /api/interrupt"))
    }

    @Test
    fun cancelOfFinishedPromptIsFalse() = runBlocking {
        val fake = Fake(cancelled = false)
        server.dispatcher = fake
        assertFalse(client().cancelPrompt(uuid))
        assertEquals(listOf("POST /api/jobs/$uuid/cancel"), fake.calls.toList())
    }

    @Test
    fun cancelAnswerWithoutFieldIsAnError() {
        server.dispatcher = Fake(cancelBody = """{"ok":true}""")
        assertThrows<IOException> { runBlocking { client().cancelPrompt(uuid) } }
    }

    @Test
    fun cancelAnswerThatIsNotABooleanIsAnError() {
        server.dispatcher = Fake(cancelBody = """{"cancelled":null}""")
        assertThrows<IOException> { runBlocking { client().cancelPrompt(uuid) } }
    }

    @Test
    fun answerUnderApiMeansNoProbeLater() = runBlocking {
        val fake = Fake()
        server.dispatcher = fake
        val c = client()
        c.queue()
        assertThrows<ComfyUiException> { runBlocking { c.objectInfo("Nope") } }
        assertEquals(listOf("GET /api/queue", "GET /api/object_info/Nope"), fake.calls.toList())
    }

    @Test
    fun unclearProbeIsAskedAgain() = runBlocking {
        // A proxy that wants a login for /api/system_stats: no answer either way, so the next 404 checks again.
        val calls = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls.add("${request.method} ${request.url.encodedPath}")
                return if (request.url.encodedPath == "/api/system_stats") {
                    MockResponse.Builder().code(200).addHeader("Content-Type", "text/html").body("<html>login</html>").build()
                } else {
                    MockResponse.Builder().code(404).build()
                }
            }
        }
        val c = client()
        repeat(2) { assertThrows<ComfyUiException> { runBlocking { c.objectInfo("Nope") } } }
        assertEquals(
            listOf("GET /api/object_info/Nope", "GET /api/system_stats", "GET /api/object_info/Nope", "GET /api/system_stats"),
            calls.toList(),
        )
    }

    @Test
    fun uploadIsResentWholeOnOldPathOnlyServer() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                bodies.add("${request.method} $path ${request.body?.utf8() ?: ""}")
                return when (path) {
                    "/comfy/system_stats" -> json(stats)
                    "/comfy/upload/image" -> json("""{"name":"cat.png","subfolder":"","type":"input"}""")
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        val c = ComfyUiClient(server.url("/comfy/").toString())
        assertEquals(FileRef("cat.png", "", "input"), c.uploadImage("pixels".toByteArray(), "cat.png"))
        assertEquals(
            listOf("POST /comfy/api/upload/image", "GET /comfy/api/system_stats", "GET /comfy/system_stats", "POST /comfy/upload/image"),
            bodies.map { it.split(" ").take(2).joinToString(" ") },
        )
        val resent = bodies.last()
        assertTrue(resent.contains("filename=\"cat.png\"") && resent.contains("pixels"), resent)
    }

    @Test
    fun cleanupWithUuidSwitchesToOldCallsWhenJobsRouteIsMissing() = runBlocking {
        val running = """{"queue_running":[[1,"$uuid",{},{},[]]],"queue_pending":[]}"""
        val fake = Fake(jobs = 405, version = "0.3.56", queue = { running })
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/api/prompt") {
                    fake.calls.add("POST /api/prompt")
                    json("""{"prompt_id":"$uuid","number":1,"node_errors":{}}""")
                } else {
                    fake.dispatch(request)
                }
        }
        val c = client()
        val wf = Workflow.parse("""{"1":{"class_type":"EmptyImage","inputs":{"width":8,"height":8,"batch_size":1,"color":0}}}""")
        assertNull(withTimeoutOrNull(1.seconds) { c.run(wf, promptId = uuid, pollInterval = 5.seconds) })
        assertEquals(1, fake.count("POST /api/jobs/$uuid/cancel"), fake.calls.toString())
        assertEquals(1, fake.count("POST /api/queue"), fake.calls.toString())
        assertEquals(1, fake.count("POST /api/interrupt"), fake.calls.toString())
        // Remembered: a cancel now goes straight to the older calls.
        c.cancelPrompt(uuid)
        assertEquals(1, fake.count("POST /api/jobs/$uuid/cancel"), fake.calls.toString())
    }

    @Test
    fun emptyIdIsRejected() {
        assertThrows<IllegalArgumentException> { runBlocking { client().cancelPrompt("") } }
    }

    @Test
    fun serverWithoutJobsRouteDeletesPendingPrompt() = runBlocking {
        val pending = """{"queue_running":[],"queue_pending":[[1,"$uuid",{},{},[]]]}"""
        val fake = Fake(jobs = 405, queue = { n -> if (n == 0) pending else emptyQueue })
        server.dispatcher = fake
        val c = client()
        assertTrue(c.cancelPrompt(uuid))
        assertEquals(
            listOf("POST /api/jobs/$uuid/cancel", "GET /api/queue", "POST /api/queue", "GET /api/queue"),
            fake.calls.toList(),
        )
        // A UUID that missed the route means the server has none: the next cancel skips it.
        assertFalse(c.cancelPrompt(uuid))
        assertEquals(1, fake.count("POST /api/jobs/$uuid/cancel"))
    }

    @Test
    fun serverWithoutJobsRouteInterruptsRunningPrompt() = runBlocking {
        val running = """{"queue_running":[[1,"p1",{},{},[]]],"queue_pending":[]}"""
        val fake = Fake(jobs = 404, version = "0.3.56", queue = { running })
        server.dispatcher = fake
        val c = client()
        assertTrue(c.cancelPrompt("p1"))
        assertEquals(1, fake.count("POST /api/interrupt"), fake.calls.toString())
        // Not a UUID, so a 404 doesn't prove the route is missing: it's tried again.
        assertTrue(c.cancelPrompt("p1"))
        assertEquals(2, fake.count("POST /api/jobs/p1/cancel"))
        assertEquals(2, fake.count("POST /api/interrupt"))
    }

    @Test
    fun cancelOnOldPathOnlyServer() = runBlocking {
        val pending = """{"queue_running":[],"queue_pending":[[1,"$uuid",{},{},[]]]}"""
        val fake = Fake(api = false, jobs = 404, queue = { n -> if (n == 0) pending else emptyQueue })
        server.dispatcher = fake
        assertTrue(client().cancelPrompt(uuid))
        assertEquals(1, fake.count("POST /queue"), fake.calls.toString())
    }

    @Test
    fun otherErrorsFromJobsRouteAreThrown() {
        server.dispatcher = Fake(jobs = 500)
        val e = assertThrows<ComfyUiException> { runBlocking { client().cancelPrompt(uuid) } }
        assertEquals(500, e.statusCode)
    }

    @Test
    fun cleanupUsesJobsRouteWhenThereIsOne() = runBlocking {
        val fake = Fake()
        server.dispatcher = fake
        val wf = Workflow.parse("""{"1":{"class_type":"EmptyImage","inputs":{"width":8,"height":8,"batch_size":1,"color":0}}}""")
        val c = client()
        // The fake answers POST /prompt with 404, which is a lost answer; queue it under a fixed id instead.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/api/prompt") {
                    fake.calls.add("POST /api/prompt")
                    json("""{"prompt_id":"$uuid","number":1,"node_errors":{}}""")
                } else {
                    fake.dispatch(request)
                }
        }
        // Long enough for the queue answer to come back on a slow machine, so cleanup makes one pass; the long
        // poll interval keeps the run's own queue checks out of the count.
        assertNull(withTimeoutOrNull(1.seconds) { c.run(wf, promptId = uuid, pollInterval = 5.seconds) })
        assertEquals(1, fake.count("POST /api/jobs/$uuid/cancel"), fake.calls.toString())
        assertEquals(0, fake.count("POST /api/queue"), fake.calls.toString())
        assertEquals(0, fake.count("POST /api/interrupt"), fake.calls.toString())
    }

    @Test
    fun jobIdCheck() {
        assertTrue(isJobId(uuid))
        for (bad in listOf("", "p1", uuid.uppercase(), uuid.replace("-", ""), "${uuid}0", "0f8fad5b-d9cb-469f-a165-70867728950g")) {
            assertFalse(isJobId(bad), bad)
        }
    }
}
