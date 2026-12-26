package io.github.happyx94.noodlepot

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.ByteBuffer

class ComfyEventTest {
    @Test
    fun parsesTextEvents() {
        val s = ComfyEvent.parse("""{"type":"status","data":{"status":{"exec_info":{"queue_remaining":3}},"sid":"abc"}}""") as ComfyEvent.Status
        assertEquals(3, s.queueRemaining)
        assertEquals("abc", s.sid)
        assertNull(s.promptId)

        val p = ComfyEvent.parse("""{"type":"progress","data":{"value":5,"max":20,"prompt_id":"p","node":"3"}}""") as ComfyEvent.Progress
        assertEquals(listOf("p", "3", 5, 20), listOf(p.promptId, p.node, p.value, p.max))

        val c = ComfyEvent.parse("""{"type":"execution_cached","data":{"nodes":["1","4"],"prompt_id":"p","timestamp":1}}""") as ComfyEvent.ExecutionCached
        assertEquals(listOf("1", "4"), c.nodes)

        val done = ComfyEvent.parse("""{"type":"executing","data":{"node":null,"prompt_id":"p"}}""") as ComfyEvent.Executing
        assertNull(done.node)

        val ex = ComfyEvent.parse(
            """{"type":"executed","data":{"node":"9","output":{"images":[{"filename":"a.png","subfolder":"","type":"temp"}]},"prompt_id":"p"}}""",
        ) as ComfyEvent.Executed
        assertEquals(listOf(FileRef("a.png", "", "temp")), ex.files)
    }

    @Test
    fun unknownAndInvalidText() {
        val u = ComfyEvent.parse("""{"type":"progress_state","data":{"prompt_id":"p","nodes":{}}}""") as ComfyEvent.Unknown
        assertEquals("progress_state", u.type)
        assertNull(ComfyEvent.parse("not json"))
        assertNull(ComfyEvent.parse("""["array"]"""))
        assertNull(ComfyEvent.parse("""{"data":{}}"""))
    }

    @Test
    fun parsesJpegPreview() {
        val e = ComfyEvent.parse(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 7, 8)) as ComfyEvent.Preview
        assertEquals("image/jpeg", e.mimeType)
        assertArrayEquals(byteArrayOf(7, 8), e.bytes)
    }

    @Test
    fun parsesPreviewWithMetadata() {
        val meta = """{"node_id":"3","prompt_id":"p","image_type":"image/png"}""".toByteArray()
        val buf = ByteBuffer.allocate(8 + meta.size + 2).putInt(4).putInt(meta.size).put(meta).put(byteArrayOf(1, 2))
        val e = ComfyEvent.parse(buf.array()) as ComfyEvent.Preview
        assertEquals("p", e.promptId)
        assertEquals("3", e.nodeId)
        assertEquals("image/png", e.mimeType)
        assertArrayEquals(byteArrayOf(1, 2), e.bytes)
    }

    @Test
    fun parsesProgressText() {
        val node = "12".toByteArray()
        val text = "downloading 40%".toByteArray()
        val buf = ByteBuffer.allocate(8 + node.size + text.size).putInt(3).putInt(node.size).put(node).put(text)
        val e = ComfyEvent.parse(buf.array()) as ComfyEvent.Text
        assertEquals("12", e.nodeId)
        assertEquals("downloading 40%", e.text)
    }

    @Test
    fun malformedBinaryIsUnknown() {
        assertEquals("binary", (ComfyEvent.parse(byteArrayOf(1)) as ComfyEvent.Unknown).type)
        // Length field larger than the frame.
        assertEquals("binary:3", (ComfyEvent.parse(byteArrayOf(0, 0, 0, 3, 0, 0, 1, 0, 65)) as ComfyEvent.Unknown).type)
        assertEquals("binary:2", (ComfyEvent.parse(byteArrayOf(0, 0, 0, 2, 1)) as ComfyEvent.Unknown).type)
    }
}

class WorkflowTest {
    @Test
    fun rejectsEditorFormat() {
        val e = assertThrows<IllegalArgumentException> { Workflow.parse("""{"nodes":[],"links":[],"version":0.4}""") }
        assertTrue(e.message!!.contains("Export (API)"), e.message)
    }

    @Test
    fun rejectsNodeWithoutClassType() {
        assertThrows<IllegalArgumentException> { Workflow.parse("""{"1":{"inputs":{}}}""") }
        assertThrows<IllegalArgumentException> { Workflow.parse("""[1,2]""") }
    }

    @Test
    fun findsByTitleAndKeepsOrder() {
        val w = Workflow.parse(
            """{"4":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":"a.safetensors"}},
               "6":{"class_type":"CLIPTextEncode","inputs":{"text":"x","clip":["4",1]},"_meta":{"title":"Positive"}},
               "7":{"class_type":"CLIPTextEncode","inputs":{"text":"y","clip":["4",1]},"_meta":{"title":"Negative"}}}""",
        )
        assertEquals(listOf("4", "6", "7"), w.nodeIds)
        assertEquals(listOf("6"), w.findByTitle("Positive"))
        assertEquals(listOf("6", "7"), w.findByClass("CLIPTextEncode"))
        assertEquals("y", w.withInput(w.findByTitle("Positive").single(), "text", "y").input("6", "text")!!.str())
        assertThrows<IllegalArgumentException> { w.withInput("99", "text", "z") }
    }
}
