package io.github.happyx94.noodlepot

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.minutes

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
}
