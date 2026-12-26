package io.github.happyx94.noodlepot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer

/**
 * A message from the ComfyUI websocket. Events about a prompt carry its [promptId]; [Status] and
 * [Connected] don't belong to any prompt.
 *
 * New event types may be added in minor releases. Keep an `else` branch when you `when` over these.
 */
public sealed class ComfyEvent {
    /** The prompt this event is about, when the server said. */
    public open val promptId: String? get() = null

    /** The socket is open. Sent once, before anything from the server. */
    public object Connected : ComfyEvent() {
        override fun toString(): String = "Connected"
    }

    /** Queue status. [sid] is set on the first status after connecting. */
    public class Status internal constructor(public val queueRemaining: Int?, public val sid: String?) : ComfyEvent() {
        override fun toString(): String = "Status(queueRemaining=$queueRemaining, sid=$sid)"
    }

    public class ExecutionStart internal constructor(override val promptId: String?) : ComfyEvent() {
        override fun toString(): String = "ExecutionStart($promptId)"
    }

    /** These nodes were skipped because their cached output was reused. */
    public class ExecutionCached internal constructor(override val promptId: String?, public val nodes: List<String>) : ComfyEvent() {
        override fun toString(): String = "ExecutionCached($promptId, $nodes)"
    }

    /** A node started running. A null [node] from older servers means the prompt is done. */
    public class Executing internal constructor(override val promptId: String?, public val node: String?, public val displayNode: String?) : ComfyEvent() {
        override fun toString(): String = "Executing($promptId, $node)"
    }

    /** Step progress inside a node, such as sampler steps. */
    public class Progress internal constructor(override val promptId: String?, public val node: String?, public val value: Int, public val max: Int) : ComfyEvent() {
        override fun toString(): String = "Progress($promptId, $node, $value/$max)"
    }

    /** A node finished and produced [output], for example `{"images": [...]}`. */
    public class Executed internal constructor(override val promptId: String?, public val node: String, public val output: JsonObject) : ComfyEvent() {
        /** Files in [output]. */
        public val files: List<FileRef>
            get() = output.values.flatMap { v -> v.arr()?.mapNotNull { FileRef.from(it.obj()) } ?: emptyList() }

        override fun toString(): String = "Executed($promptId, $node)"
    }

    public class ExecutionSuccess internal constructor(override val promptId: String?) : ComfyEvent() {
        override fun toString(): String = "ExecutionSuccess($promptId)"
    }

    public class ExecutionError internal constructor(
        override val promptId: String?,
        public val nodeId: String?,
        public val nodeType: String?,
        public val exceptionType: String?,
        public val exceptionMessage: String?,
        public val traceback: List<String>,
    ) : ComfyEvent() {
        override fun toString(): String = "ExecutionError($promptId, $nodeId, $exceptionType: $exceptionMessage)"
    }

    public class ExecutionInterrupted internal constructor(override val promptId: String?, public val nodeId: String?) : ComfyEvent() {
        override fun toString(): String = "ExecutionInterrupted($promptId, $nodeId)"
    }

    /** A live preview image while a sampler runs. [mimeType] is `image/jpeg` or `image/png`. */
    public class Preview internal constructor(
        public val mimeType: String,
        public val bytes: ByteArray,
        override val promptId: String?,
        public val nodeId: String?,
    ) : ComfyEvent() {
        override fun toString(): String = "Preview($mimeType, ${bytes.size} bytes, $promptId)"
    }

    /** Progress text a node sent, for example from a downloader node. */
    public class Text internal constructor(public val nodeId: String, public val text: String) : ComfyEvent() {
        override fun toString(): String = "Text($nodeId, $text)"
    }

    /** Anything this library doesn't model yet. Binary messages show up with type `binary:<n>`. */
    public class Unknown internal constructor(
        public val type: String,
        public val data: JsonElement?,
        override val promptId: String? = null,
    ) : ComfyEvent() {
        override fun toString(): String = "Unknown($type)"
    }

    public companion object {
        /** Parse a text websocket message. Returns null if it isn't a `{"type": ..., "data": ...}` object. */
        @JvmStatic
        public fun parse(text: String): ComfyEvent? {
            val msg = try {
                Json.parseToJsonElement(text).obj()
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null
            val type = msg["type"].str() ?: return null
            val data = msg["data"].obj() ?: EMPTY_OBJECT
            val pid = data["prompt_id"].str()
            return when (type) {
                "status" -> Status(data["status"].obj()?.get("exec_info").obj()?.get("queue_remaining").int(), data["sid"].str())
                "execution_start" -> ExecutionStart(pid)
                "execution_cached" -> ExecutionCached(pid, data["nodes"].strings())
                "executing" -> Executing(pid, data["node"].str(), data["display_node"].str())
                "progress" -> Progress(pid, data["node"].str(), data["value"].int() ?: 0, data["max"].int() ?: 0)
                "executed" -> {
                    val node = data["node"].str()
                    if (node == null) Unknown(type, msg["data"], pid) else Executed(pid, node, data["output"].obj() ?: EMPTY_OBJECT)
                }
                "execution_success" -> ExecutionSuccess(pid)
                "execution_error" -> ExecutionError(
                    pid,
                    data["node_id"].str(),
                    data["node_type"].str(),
                    data["exception_type"].str(),
                    data["exception_message"].str(),
                    data["traceback"].strings(),
                )
                "execution_interrupted" -> ExecutionInterrupted(pid, data["node_id"].str())
                else -> Unknown(type, msg["data"], pid)
            }
        }

        /** Parse a binary websocket message. */
        @JvmStatic
        public fun parse(bytes: ByteArray): ComfyEvent {
            if (bytes.size < 4) return Unknown("binary", null)
            val buf = ByteBuffer.wrap(bytes)
            val kind = buf.int
            return try {
                when (kind) {
                    PREVIEW_IMAGE -> {
                        val imageType = buf.int
                        Preview(if (imageType == 2) "image/png" else "image/jpeg", rest(buf), null, null)
                    }
                    TEXT -> {
                        val node = readString(buf)
                        Text(node, String(rest(buf), Charsets.UTF_8))
                    }
                    PREVIEW_IMAGE_WITH_METADATA -> {
                        val meta = Json.parseToJsonElement(readString(buf)).obj() ?: EMPTY_OBJECT
                        Preview(meta["image_type"].str() ?: "image/png", rest(buf), meta["prompt_id"].str(), meta["node_id"].str())
                    }
                    else -> Unknown("binary:$kind", null)
                }
            } catch (_: RuntimeException) {
                // Truncated or malformed frame: keep the socket going.
                Unknown("binary:$kind", null)
            }
        }

        private const val PREVIEW_IMAGE = 1
        private const val TEXT = 3
        private const val PREVIEW_IMAGE_WITH_METADATA = 4

        private fun rest(buf: ByteBuffer): ByteArray = ByteArray(buf.remaining()).also { buf.get(it) }

        private fun readString(buf: ByteBuffer): String {
            val len = buf.int
            require(len >= 0 && len <= buf.remaining()) { "bad length" }
            val b = ByteArray(len).also { buf.get(it) }
            return String(b, Charsets.UTF_8)
        }
    }
}
