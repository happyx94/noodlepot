package io.github.happyx94.noodlepot

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ComfyUiClientTest {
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

    private fun client(path: String = "/") = ComfyUiClient(server.url(path).toString(), clientId = "c1")

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun RecordedRequest.text(): String = body?.utf8() ?: ""

    private val workflow = Workflow.parse(
        """{"1":{"class_type":"EmptyImage","inputs":{"width":8,"height":8,"batch_size":1,"color":0}},
           "2":{"class_type":"SaveImage","inputs":{"images":["1",0],"filename_prefix":"t"}}}""",
    )

    @Test
    fun queuePromptSendsWorkflowAndClientId() = runBlocking {
        server.enqueue(json("""{"prompt_id":"p1","number":7,"node_errors":{}}"""))
        val q = client().queuePrompt(workflow)
        assertEquals("p1", q.promptId)
        assertEquals(7.0, q.number)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/prompt", req.url.encodedPath)
        val body = Json.parseToJsonElement(req.text()).jsonObject
        assertEquals("c1", body["client_id"]!!.jsonPrimitive.content)
        assertEquals(workflow.toJson(), body["prompt"])
        assertNull(body["front"])
    }

    @Test
    fun rejectedPromptCarriesNodeErrors() = runBlocking {
        server.enqueue(
            json(
                """{"error":{"type":"prompt_outputs_failed_validation","message":"Prompt outputs failed validation","details":"","extra_info":{}},
                   "node_errors":{"2":{"errors":[{"type":"required_input_missing","message":"Required input is missing"}],"class_type":"SaveImage"}}}""",
                400,
            ),
        )
        val e = assertThrows<PromptRejectedException> { runBlocking { client().queuePrompt(workflow) } }
        assertEquals(400, e.statusCode)
        assertEquals("prompt_outputs_failed_validation", e.errorType)
        assertEquals(setOf("2"), e.nodeErrors.keys)
        assertTrue(e.message!!.contains("nodes 2"), e.message)
    }

    @Test
    fun otherErrorsAreComfyUiException() = runBlocking {
        server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
        val e = assertThrows<ComfyUiException> { runBlocking { client().queue() } }
        assertEquals(502, e.statusCode)
        assertEquals("bad gateway", e.body)
    }

    @Test
    fun pathPrefixIsKept() = runBlocking {
        server.enqueue(json("""{"queue_running":[[1,"a",{},{},[]]],"queue_pending":[[2,"b",{},{},[]],[3,"c",{},{},[]]]}"""))
        val q = client("/comfy/").queue()
        assertEquals(listOf("a"), q.running.map { it.promptId })
        assertEquals(listOf("b", "c"), q.pending.map { it.promptId })
        assertEquals("/comfy/api/queue", server.takeRequest().url.encodedPath)
    }

    @Test
    fun historyParsesOutputs() = runBlocking {
        server.enqueue(
            json(
                """{"p1":{"prompt":[],"outputs":{"9":{"images":[{"filename":"a_00001_.png","subfolder":"x","type":"output"}],"text":["hi"]},
                   "10":{"gifs":[{"filename":"v.mp4","subfolder":"","type":"output","format":"video/h264-mp4"}]}},
                   "status":{"status_str":"success","completed":true,"messages":[["execution_start",{"prompt_id":"p1"}]]}}}""",
            ),
        )
        val h = client().history("p1")!!
        assertTrue(h.succeeded)
        assertEquals(listOf(FileRef("a_00001_.png", "x"), FileRef("v.mp4", "")), h.files().map { it.file })
        assertEquals(listOf("9"), h.files("images").map { it.nodeId })
        assertEquals("execution_start", h.messages.single().event)
        assertEquals("/api/history/p1", server.takeRequest().url.encodedPath)
    }

    @Test
    fun missingHistoryIsNull() = runBlocking {
        server.enqueue(json("{}"))
        assertNull(client().history("nope"))
    }

    @Test
    fun viewSendsFileQueryAndStreams() = runBlocking {
        val png = byteArrayOf(-119, 80, 78, 71, 1, 2, 3)
        server.enqueue(MockResponse.Builder().body(okio.Buffer().write(png)).build())
        server.enqueue(MockResponse.Builder().body(okio.Buffer().write(png)).build())
        val c = client()
        val ref = FileRef("a b.png", "sub/dir", FileRef.TEMP)
        assertArrayEquals(png, c.view(ref))
        val out = ByteArrayOutputStream()
        assertEquals(png.size.toLong(), c.download(ref, out))
        assertArrayEquals(png, out.toByteArray())
        val url = server.takeRequest().url
        assertEquals("/api/view", url.encodedPath)
        assertEquals("a b.png", url.queryParameter("filename"))
        assertEquals("sub/dir", url.queryParameter("subfolder"))
        assertEquals("temp", url.queryParameter("type"))
    }

    @Test
    fun uploadImageSendsMultipart() = runBlocking {
        server.enqueue(json("""{"name":"cat (1).png","subfolder":"","type":"input"}"""))
        val ref = client().uploadImage(byteArrayOf(1, 2, 3), "cat.png", overwrite = true)
        assertEquals(FileRef("cat (1).png", "", "input"), ref)
        val req = server.takeRequest()
        assertEquals("/api/upload/image", req.url.encodedPath)
        assertTrue(req.headers["Content-Type"]!!.startsWith("multipart/form-data"))
        val body = req.text()
        assertTrue(body.contains("name=\"image\"; filename=\"cat.png\""), body)
        assertTrue(body.contains("Content-Type: image/png"), body)
        assertTrue(body.contains("name=\"overwrite\"\r\n\r\ntrue"), body)
    }

    @Test
    fun systemStatsAndModels() = runBlocking {
        server.enqueue(
            json(
                """{"system":{"os":"posix","comfyui_version":"0.50.0","python_version":"3.12"},
                   "devices":[{"name":"cpu","type":"cpu","vram_total":17179869184,"vram_free":8589934592}]}""",
            ),
        )
        server.enqueue(json("""["checkpoints","loras"]"""))
        val c = client()
        val s = c.systemStats()
        assertEquals("0.50.0", s.comfyuiVersion)
        assertEquals(17179869184L, s.devices.single().vramTotal)
        assertEquals(listOf("checkpoints", "loras"), c.modelFolders())
    }

    @Test
    fun interruptSendsPromptId() = runBlocking {
        server.enqueue(MockResponse.Builder().build())
        client().interrupt("p9")
        val req = server.takeRequest()
        assertEquals("/api/interrupt", req.url.encodedPath)
        assertEquals("""{"prompt_id":"p9"}""", req.text())
    }

    // ---- run() against a fake server with a websocket ----

    private inner class FakeComfy(
        private val events: (WebSocket) -> Unit,
        private val historyBodies: List<String>,
        private val wsWorks: Boolean = true,
        private val queueBody: String = """{"queue_running":[[1,"p1",{},{},[]]],"queue_pending":[]}""",
    ) : Dispatcher() {
        val serverSocket = AtomicReference<WebSocket>()
        val opened = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        val wsClientIds = CopyOnWriteArrayList<String>()
        private var historyCalls = 0

        override fun dispatch(request: RecordedRequest): MockResponse {
            val raw = request.url.encodedPath
            paths.add("${request.method} $raw")
            // Like a current ComfyUI, answer core routes with or without the /api prefix.
            val path = raw.removePrefix("/api")
            bodies.add("${request.method} $path ${request.text()}")
            if (path == "/ws") wsClientIds.add(request.url.queryParameter("clientId") ?: "")
            return when {
                path == "/ws" && wsWorks -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverSocket.set(webSocket)
                        webSocket.send("""{"type":"status","data":{"status":{"exec_info":{"queue_remaining":0}},"sid":"c1"}}""")
                        opened.countDown()
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                }).build()
                path == "/prompt" -> {
                    if (wsWorks) {
                        opened.await(5, TimeUnit.SECONDS)
                        events(serverSocket.get())
                    }
                    json("""{"prompt_id":"p1","number":1,"node_errors":{}}""")
                }
                path == "/history/p1" -> json(historyBodies[minOf(historyCalls++, historyBodies.size - 1)])
                path == "/queue" && request.method == "GET" -> json(queueBody)
                path == "/queue" || path == "/interrupt" -> MockResponse.Builder().build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    private val doneHistory =
        """{"p1":{"outputs":{"2":{"images":[{"filename":"t_00001_.png","subfolder":"","type":"output"}]}},"status":{"status_str":"success","completed":true,"messages":[]}}}"""

    @Test
    fun runFollowsSocketThenReturnsHistory() = runBlocking {
        val fake = FakeComfy(events = { ws ->
            ws.send("""{"type":"execution_start","data":{"prompt_id":"p1"}}""")
            ws.send("""{"type":"executing","data":{"node":"1","display_node":"1","prompt_id":"other"}}""")
            ws.send("""{"type":"executing","data":{"node":"1","display_node":"1","prompt_id":"p1"}}""")
            ws.send("""{"type":"progress","data":{"value":1,"max":2,"prompt_id":"p1","node":"1"}}""")
            ws.send(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2, 9, 9).toByteString())
            ws.send("""{"type":"executed","data":{"node":"2","display_node":"2","output":{"images":[{"filename":"t_00001_.png","subfolder":"","type":"output"}]},"prompt_id":"p1"}}""")
            ws.send("""{"type":"execution_success","data":{"prompt_id":"p1","timestamp":1}}""")
        }, historyBodies = listOf("{}", doneHistory))
        server.dispatcher = fake
        val seen = CopyOnWriteArrayList<ComfyEvent>()
        val h = withTimeout(10.seconds) { client().run(workflow, promptId = "p1", pollInterval = 20.milliseconds) { seen.add(it) } }
        assertEquals("t_00001_.png", h.files("images").single().file.filename)
        val kinds = seen.map { it::class.simpleName }
        assertEquals(
            listOf("Status", "ExecutionStart", "Executing", "Progress", "Preview", "Executed", "ExecutionSuccess"),
            kinds,
        )
        assertEquals("image/png", (seen[4] as ComfyEvent.Preview).mimeType)
        assertEquals(listOf("GET /ws", "POST /api/prompt", "GET /api/history/p1", "GET /api/history/p1"), fake.paths.toList())
        // run() uses its own socket client id, not the client's, and queues with that same id.
        val wsId = fake.wsClientIds.single()
        assertTrue(wsId != "c1" && wsId.isNotEmpty())
        val prompt = Json.parseToJsonElement(fake.bodies.first { it.startsWith("POST /prompt") }.removePrefix("POST /prompt ")).jsonObject
        assertEquals(wsId, prompt["client_id"]!!.jsonPrimitive.content)
        assertEquals("p1", prompt["prompt_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun runThrowsOnExecutionError() = runBlocking {
        server.dispatcher = FakeComfy(events = { ws ->
            ws.send(
                """{"type":"execution_error","data":{"prompt_id":"p1","node_id":"2","node_type":"SaveImage",
                   "exception_message":"disk full\n","exception_type":"OSError","traceback":["a","b"]}}""",
            )
        }, historyBodies = listOf("{}"))
        val e = assertThrows<ExecutionFailedException> { runBlocking { withTimeout(10.seconds) { client().run(workflow, promptId = "p1") } } }
        assertEquals("2", e.nodeId)
        assertEquals("OSError", e.exceptionType)
        assertEquals(listOf("a", "b"), e.traceback)
        assertEquals("prompt p1 failed at node 2 (SaveImage): disk full", e.message)
    }

    @Test
    fun runThrowsOnInterrupt() = runBlocking {
        server.dispatcher = FakeComfy(events = { ws ->
            ws.send("""{"type":"execution_interrupted","data":{"prompt_id":"p1","node_id":"1","node_type":"x","executed":[]}}""")
        }, historyBodies = listOf("{}"))
        assertThrows<ExecutionInterruptedException> { runBlocking { withTimeout(10.seconds) { client().run(workflow, promptId = "p1") } } }
        Unit
    }

    @Test
    fun runFallsBackToPollingWithoutSocket() = runBlocking {
        val fake = FakeComfy(events = {}, historyBodies = listOf("{}", "{}", doneHistory), wsWorks = false)
        server.dispatcher = fake
        val h = withTimeout(10.seconds) { client().run(workflow, promptId = "p1", pollInterval = 20.milliseconds) }
        assertTrue(h.succeeded)
        assertEquals(listOf("GET /ws", "POST /api/prompt", "GET /api/history/p1", "GET /api/history/p1", "GET /api/history/p1"), fake.paths.toList())
    }

    @Test
    fun pollingReportsErrorFromHistory() = runBlocking {
        val failed =
            """{"p1":{"outputs":{},"status":{"status_str":"error","completed":false,"messages":[["execution_error",{"prompt_id":"p1","node_id":"1","node_type":"EmptyImage","exception_message":"boom","exception_type":"ValueError","traceback":[]}]]}}}"""
        server.dispatcher = FakeComfy(events = {}, historyBodies = listOf(failed), wsWorks = false)
        val e = assertThrows<ExecutionFailedException> { runBlocking { withTimeout(10.seconds) { client().run(workflow, promptId = "p1") } } }
        assertEquals("ValueError", e.exceptionType)
    }

    @Test
    fun cancelledRunCleansUpOnServer() = runBlocking {
        val fake = FakeComfy(events = {}, historyBodies = listOf("{}"))
        server.dispatcher = fake
        val r = withTimeoutOrNull(1.seconds) { client().run(workflow, promptId = "p1", pollInterval = 50.milliseconds) }
        assertNull(r)
        val paths = fake.paths.toList()
        val bodies = fake.bodies.toList()
        assertTrue(bodies.contains("""POST /queue {"delete":["p1"]}"""), bodies.toString())
        assertTrue(bodies.contains("""POST /interrupt {"prompt_id":"p1"}"""), bodies.toString())
    }

    @Test
    fun runFallsBackWhenSocketDropsMidway() = runBlocking {
        val fake = FakeComfy(events = { ws ->
            ws.send("""{"type":"execution_start","data":{"prompt_id":"p1"}}""")
            ws.close(1001, "going away")
        }, historyBodies = listOf("{}", doneHistory))
        server.dispatcher = fake
        val h = withTimeout(10.seconds) { client().run(workflow, promptId = "p1", pollInterval = 20.milliseconds) }
        assertTrue(h.succeeded)
    }

    @Test
    fun oldServerExecutingNullEndsRun() = runBlocking {
        server.dispatcher = FakeComfy(events = { ws ->
            ws.send("""{"type":"executing","data":{"node":"1","prompt_id":"p1"}}""")
            ws.send("""{"type":"executing","data":{"node":null,"prompt_id":"p1"}}""")
        }, historyBodies = listOf(doneHistory))
        val h = withTimeout(10.seconds) { client().run(workflow, promptId = "p1") }
        assertTrue(h.succeeded)
    }

    @Test
    fun lostPromptThrows() = runBlocking {
        server.dispatcher = FakeComfy(
            events = {},
            historyBodies = listOf("{}"),
            wsWorks = false,
            queueBody = """{"queue_running":[],"queue_pending":[]}""",
        )
        assertThrows<PromptLostException> {
            runBlocking { withTimeout(10.seconds) { client().run(workflow, promptId = "p1", pollInterval = 10.milliseconds) } }
        }
        Unit
    }

    @Test
    fun workflowInputsAreCopied() {
        val w2 = workflow.withInput("1", "width", 64).withInput("2", "filename_prefix", "x")
        assertEquals(JsonPrimitive(8), workflow.input("1", "width"))
        assertEquals(JsonPrimitive(64), w2.input("1", "width"))
        assertEquals(listOf("2"), w2.findByClass("SaveImage"))
        val extra = buildJsonObject { put("a", 1) }
        assertEquals(extra, w2.withInput("1", "meta", extra).input("1", "meta"))
    }
}
