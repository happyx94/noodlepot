package io.github.happyx94.noodlepot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Runs against a real server when COMFYUI_URL is set; CI starts a CPU-only ComfyUI for it. */
class IntegrationTest {
    private val url = System.getenv("COMFYUI_URL").orEmpty()

    @Test
    fun uploadRunAndDownload(): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)

        assertNotNull(comfy.systemStats().comfyuiVersion)
        assertNotNull(comfy.objectInfo("SaveImage"))

        val img = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) for (y in 0 until 8) img.setRGB(x, y, 0xFF0000)
        val png = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        val uploaded = comfy.uploadImage(png, "noodlepot-red.png", overwrite = true)
        assertEquals("input", uploaded.type)

        val workflow = Workflow.parse(
            """{"1":{"class_type":"LoadImage","inputs":{"image":"${uploaded.inputPath}"}},
               "2":{"class_type":"ImageInvert","inputs":{"image":["1",0]}},
               "3":{"class_type":"SaveImage","inputs":{"images":["2",0],"filename_prefix":"noodlepot_it"}}}""",
        )
        val events = CopyOnWriteArrayList<ComfyEvent>()
        val result = withTimeout(3.minutes) { comfy.run(workflow) { events.add(it) } }
        assertTrue(result.succeeded, result.toString())
        assertTrue(events.any { it is ComfyEvent.Executed && it.node == "3" }, events.toString())
        assertTrue(events.any { it is ComfyEvent.ExecutionSuccess }, events.toString())

        val out = result.files("images").single().file
        val back = ImageIO.read(ByteArrayInputStream(comfy.view(out)))
        assertEquals(0x00FFFF, back.getRGB(4, 4) and 0xFFFFFF)

        assertTrue(comfy.history(5).any { it.promptId == result.promptId })
        comfy.queue()
    }

    @Test
    fun badWorkflowIsRejected() = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)
        val bad = Workflow.parse("""{"1":{"class_type":"SaveImage","inputs":{"filename_prefix":"x"}}}""")
        val e = assertThrows<PromptRejectedException> { runBlocking { comfy.queuePrompt(bad) } }
        assertEquals(400, e.statusCode)
        assertTrue(e.nodeErrors.containsKey("1"), e.body)
    }

    /** More concurrent runs than OkHttp's default per-host limit (5), each with its own open websocket. */
    @Test
    fun concurrentRunsOnOneClient(): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)
        val colors = listOf(0x112233, 0x445566, 0x778899, 0xAABBCC, 0x102030, 0x405060, 0x708090, 0xA0B0C0)

        val runs = withTimeout(3.minutes) {
            colors.mapIndexed { i, color ->
                async {
                    val events = CopyOnWriteArrayList<ComfyEvent>()
                    val input = comfy.uploadImage(solidPng(color), "noodlepot-conc-$i.png", overwrite = true)
                    val result = comfy.run(invertWorkflow(input, "noodlepot_conc_$i")) { events.add(it) }
                    Run(i, color, result, events)
                }
            }.awaitAll()
        }

        val ids = runs.map { it.result.promptId }
        assertEquals(ids.size, ids.toSet().size, ids.toString())
        for ((i, color, result, events) in runs) {
            assertTrue(result.succeeded, result.toString())
            assertEquals(result.promptId, events.filterIsInstance<ComfyEvent.ExecutionStart>().single().promptId)
            assertTrue(events.any { it is ComfyEvent.ExecutionSuccess }, events.toString())
            val out = result.files("images").single().file
            assertTrue(out.filename.startsWith("noodlepot_conc_${i}_"), out.toString())
            val back = ImageIO.read(ByteArrayInputStream(comfy.view(out)))
            // ComfyUI works in floats, so a channel can come back one step off.
            val want = color.inv() and 0xFFFFFF
            val got = back.getRGB(4, 4) and 0xFFFFFF
            for (shift in intArrayOf(0, 8, 16)) {
                val diff = ((want shr shift) and 0xFF) - ((got shr shift) and 0xFF)
                assertTrue(diff in -1..1, "run ${result.promptId}: want %06x got %06x".format(want, got))
            }
        }
    }

    /** Cancelling one of several runs removes only that prompt; the others finish. */
    @Test
    fun cancelOneOfSeveralRuns(): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)
        val input = comfy.uploadImage(solidPng(0x336699), "noodlepot-cancel.png", overwrite = true)
        // A slow first prompt keeps the others pending; it is interrupted at the end.
        val blocker = blocker()

        withTimeout(3.minutes) {
            val blockerStarted = CompletableDeferred<Unit>()
            val blockerId = UUID.randomUUID().toString()
            val first = async {
                // runCatching: a failed async child would cancel the whole test scope.
                runCatching {
                    comfy.run(blocker, promptId = blockerId) {
                        if (it is ComfyEvent.ExecutionStart) blockerStarted.complete(Unit)
                    }
                }
            }
            blockerStarted.await()
            val victimId = UUID.randomUUID().toString()
            val victim = launch {
                comfy.run(invertWorkflow(input, "noodlepot_victim"), promptId = victimId)
            }
            val survivor = async { comfy.run(invertWorkflow(input, "noodlepot_survivor")) }

            // Wait until the server lists the victim as pending, then cancel it.
            val pending = withTimeoutOrNull(20.seconds) {
                while (comfy.queue().pending.none { it.promptId == victimId }) delay(100)
            }
            assertNotNull(pending, "victim never showed up as pending")
            victim.cancelAndJoin()

            val q = comfy.queue()
            assertTrue((q.running + q.pending).none { it.promptId == victimId }, "victim still queued: $q")
            comfy.interrupt(blockerId)
            val stopped = first.await().exceptionOrNull()
            assertTrue(stopped is ExecutionInterruptedException, "blocker: $stopped")
            assertTrue(survivor.await().succeeded)
            assertNull(comfy.history(victimId), "cancelled prompt ran anyway")
        }
    }

    /** Cancelling a run while its prompt runs interrupts it on the server. */
    @Test
    fun cancelWhileRunningInterrupts(): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)
        withTimeout(3.minutes) {
            val started = CompletableDeferred<Unit>()
            val id = UUID.randomUUID().toString()
            val job = launch {
                comfy.run(blocker(), promptId = id) { if (it is ComfyEvent.ExecutionStart) started.complete(Unit) }
            }
            started.await()
            job.cancelAndJoin()
            // ComfyUI acts on an interrupt between nodes, and one blur can outlast cleanup on a slow machine.
            val gone = withTimeoutOrNull(20.seconds) {
                while (comfy.queue().let { q -> (q.running + q.pending).any { it.promptId == id } }) delay(100)
            }
            assertNotNull(gone, "still queued after cancel: ${comfy.queue()}")
            val h = withTimeoutOrNull(20.seconds) {
                var e = comfy.history(id)
                while (e == null || e.statusText == null) {
                    delay(100)
                    e = comfy.history(id)
                }
                e
            }
            assertNotNull(h, "no history for the interrupted prompt")
            assertTrue(h!!.messages.any { it.event == "execution_interrupted" }, h.toString())
        }
    }

    /**
     * The queue request reaches the server only after the run was cancelled, as when the answer is lost. The
     * gate below holds the real request until the call is cancelled, then sends a copy once cleanup's first
     * pass has checked the queue, so it lands between the two passes. A one-pass cleanup leaves it queued. A
     * blocker keeps it pending meanwhile.
     */
    @Test
    fun promptLandingAfterTheFirstCleanupCheckIsRemoved() = lateQueueRequest(oldCalls = false)

    /** The same on the older cleanup calls, a queue delete and a queue check, as on servers before 0.26.0. */
    @Test
    fun promptLandingAfterTheFirstCleanupCheckIsRemovedOnOldCalls() = lateQueueRequest(oldCalls = true)

    private fun lateQueueRequest(oldCalls: Boolean): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val plain = OkHttpClient()
        val gated = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Int>()
        val held = AtomicReference<Request>()
        val gate = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                req.method == "POST" && path.endsWith("/prompt") -> {
                    held.set(req)
                    gated.complete(Unit)
                    while (!chain.call().isCanceled()) Thread.sleep(5)
                    throw IOException("Canceled")
                }
                // The queue request never answered, so the first jobs cancel call or /queue check is the end of
                // cleanup's first pass.
                !late.isCompleted && (req.method == "GET" && path.endsWith("/queue") || isJobsCancel(req)) -> {
                    val res = chain.proceed(req)
                    late.complete(runCatching { plain.newCall(held.get()).execute().use { it.code } }.getOrDefault(-1))
                    res
                }
                else -> chain.proceed(req)
            }
        }
        val comfy = ComfyUiClient(url)
        val gatedComfy = ComfyUiClient(url, OkHttpClient.Builder().addInterceptor(gate).build())
        if (oldCalls) gatedComfy.useOldCancelCalls()
        val input = comfy.uploadImage(solidPng(0x996633), "noodlepot-late.png", overwrite = true)

        withTimeout(3.minutes) {
            val blockerStarted = CompletableDeferred<Unit>()
            val blockerId = UUID.randomUUID().toString()
            val first = async {
                runCatching {
                    comfy.run(blocker(), promptId = blockerId) {
                        if (it is ComfyEvent.ExecutionStart) blockerStarted.complete(Unit)
                    }
                }
            }
            blockerStarted.await()

            val lateId = UUID.randomUUID().toString()
            val job = launch { gatedComfy.run(invertWorkflow(input, "noodlepot_late"), promptId = lateId) }
            gated.await()
            job.cancelAndJoin()

            assertEquals(200, late.await(), "the late queue request failed")
            val q = comfy.queue()
            assertTrue((q.running + q.pending).none { it.promptId == lateId }, "late prompt still queued: $q")
            assertTrue(q.running.any { it.promptId == blockerId }, "cleanup stopped the blocker: $q")
            comfy.interrupt(blockerId)
            assertTrue(first.await().exceptionOrNull() is ExecutionInterruptedException)
            delay(500)
            assertNull(comfy.history(lateId), "late prompt ran anyway")
            assertEquals(!oldCalls, gatedComfy.usesJobsCancel)
        }
    }

    private fun isJobsCancel(req: Request) =
        req.method == "POST" && req.url.encodedPath.let { it.contains("/api/jobs/") && it.endsWith("/cancel") }

    /**
     * cancelPrompt drops a pending prompt without touching the one running in front of it, stops a running one,
     * and gives false for finished and unknown ids.
     */
    @Test
    fun cancelPromptOnJobsApi() = cancelPromptCase(oldCalls = false)

    /** The same on the older calls: a queue delete, and an interrupt by id for the running one. */
    @Test
    fun cancelPromptOnOldCalls() = cancelPromptCase(oldCalls = true)

    private fun cancelPromptCase(oldCalls: Boolean): Unit = runBlocking {
        assumeTrue(url.isNotBlank(), "COMFYUI_URL not set")
        val comfy = ComfyUiClient(url)
        if (oldCalls) comfy.useOldCancelCalls()
        withTimeout(3.minutes) {
            val blocker = comfy.queuePrompt(blocker(), UUID.randomUUID().toString()).promptId
            val waiting = comfy.queuePrompt(blocker(), UUID.randomUUID().toString()).promptId
            val started = withTimeoutOrNull(60.seconds) {
                while (comfy.queue().running.none { it.promptId == blocker }) delay(50)
            }
            assertNotNull(started, "the blocker never started: ${comfy.queue()}")

            assertTrue(comfy.cancelPrompt(waiting))
            val q = comfy.queue()
            assertTrue((q.running + q.pending).none { it.promptId == waiting }, "pending prompt still queued: $q")
            assertTrue(q.running.any { it.promptId == blocker }, "cancelling the pending prompt stopped the blocker: $q")

            assertTrue(comfy.cancelPrompt(blocker))
            // ComfyUI acts on an interrupt between nodes, and one blur can outlast the wait on a slow machine.
            val gone = withTimeoutOrNull(20.seconds) {
                while (comfy.queue().running.any { it.promptId == blocker }) delay(100)
            }
            assertNotNull(gone, "still running after cancel: ${comfy.queue()}")
            val h = withTimeoutOrNull(20.seconds) {
                var e = comfy.history(blocker)
                while (e == null || e.statusText == null) {
                    delay(100)
                    e = comfy.history(blocker)
                }
                e
            }
            assertNotNull(h, "no history for the cancelled prompt")
            assertTrue(h!!.messages.any { it.event == "execution_interrupted" }, h.toString())
            assertEquals(!oldCalls, comfy.usesJobsCancel)

            assertFalse(comfy.cancelPrompt(blocker), "finished prompt")
            assertFalse(comfy.cancelPrompt(UUID.randomUUID().toString()), "unknown prompt")
            assertNull(comfy.history(waiting), "cancelled pending prompt ran anyway")
        }
    }

    /**
     * A slow prompt to keep others pending. Tests interrupt it, so it never has to finish; ComfyUI checks for
     * that between nodes, hence the chain of blurs. The random color keeps the cache from answering it
     * instantly on a rerun.
     */
    private fun blocker() = Workflow.parse(
        """{"1":{"class_type":"EmptyImage","inputs":{"width":1024,"height":1024,"batch_size":4,"color":${Random.nextInt(1, 0xFFFFFF)}}},
           "2":{"class_type":"ImageBlur","inputs":{"image":["1",0],"blur_radius":31,"sigma":10.0}},
           "3":{"class_type":"ImageBlur","inputs":{"image":["2",0],"blur_radius":31,"sigma":10.0}},
           "4":{"class_type":"ImageBlur","inputs":{"image":["3",0],"blur_radius":31,"sigma":10.0}},
           "5":{"class_type":"ImageBlur","inputs":{"image":["4",0],"blur_radius":31,"sigma":10.0}},
           "6":{"class_type":"ImageBlur","inputs":{"image":["5",0],"blur_radius":31,"sigma":10.0}},
           "7":{"class_type":"ImageBlur","inputs":{"image":["6",0],"blur_radius":31,"sigma":10.0}},
           "8":{"class_type":"PreviewImage","inputs":{"images":["7",0]}}}""",
    )

    private data class Run(val index: Int, val color: Int, val result: HistoryEntry, val events: List<ComfyEvent>)

    private fun solidPng(rgb: Int): ByteArray {
        val img = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) for (y in 0 until 8) img.setRGB(x, y, rgb)
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private fun invertWorkflow(input: FileRef, prefix: String) = Workflow.parse(
        """{"1":{"class_type":"LoadImage","inputs":{"image":"${input.inputPath}"}},
           "2":{"class_type":"ImageInvert","inputs":{"image":["1",0]}},
           "3":{"class_type":"SaveImage","inputs":{"images":["2",0],"filename_prefix":"$prefix"}}}""",
    )
}
