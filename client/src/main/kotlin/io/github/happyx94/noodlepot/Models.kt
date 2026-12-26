package io.github.happyx94.noodlepot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * A file on the server, as ComfyUI names it in history outputs and upload responses.
 *
 * [type] is the server folder: [INPUT], [OUTPUT] or [TEMP].
 */
public class FileRef(
    public val filename: String,
    public val subfolder: String = "",
    public val type: String = OUTPUT,
) {
    /**
     * The value a `LoadImage`-style node expects for this file: `subfolder/filename`, or just the filename
     * when there is no subfolder.
     */
    public val inputPath: String get() = if (subfolder.isEmpty()) filename else "$subfolder/$filename"

    override fun equals(other: Any?): Boolean =
        other is FileRef && other.filename == filename && other.subfolder == subfolder && other.type == type

    override fun hashCode(): Int = (filename.hashCode() * 31 + subfolder.hashCode()) * 31 + type.hashCode()

    override fun toString(): String = "FileRef(filename=$filename, subfolder=$subfolder, type=$type)"

    public companion object {
        public const val INPUT: String = "input"
        public const val OUTPUT: String = "output"
        public const val TEMP: String = "temp"

        internal fun from(o: JsonObject?): FileRef? {
            val name = o?.get("filename").str() ?: o?.get("name").str() ?: return null
            return FileRef(name, o?.get("subfolder").str() ?: "", o?.get("type").str() ?: OUTPUT)
        }
    }
}

/** One file listed under a node's output in a history entry, such as an image, video or audio file. */
public class OutputFile internal constructor(
    /** The node that produced it. */
    public val nodeId: String,
    /** The output key it was listed under, for example `images`, `gifs`, `video` or `audio`. */
    public val kind: String,
    public val file: FileRef,
) {
    override fun toString(): String = "OutputFile(nodeId=$nodeId, kind=$kind, file=$file)"
}

/** The server's answer to a queued prompt. */
public class QueuedPrompt internal constructor(
    public val promptId: String,
    /** Queue position number the server gave it. */
    public val number: Double,
    /** Validation errors for output nodes that were skipped. Usually empty. */
    public val nodeErrors: JsonObject,
) {
    override fun toString(): String = "QueuedPrompt(promptId=$promptId, number=$number)"
}

/** One finished (or failed) prompt from `/history`. [raw] has everything the server sent. */
public class HistoryEntry internal constructor(
    public val promptId: String,
    public val raw: JsonObject,
) {
    private val status: JsonObject? get() = raw["status"].obj()

    /** `success` or `error`, or null on servers that don't report it. */
    public val statusText: String? get() = status?.get("status_str").str()

    /** True once the server marked the prompt complete. */
    public val completed: Boolean get() = status?.get("completed").bool() ?: false

    /** True when the prompt finished without an execution error. */
    public val succeeded: Boolean get() = completed && statusText != "error"

    /** Output per node id, as the server sent it. */
    public val outputs: Map<String, JsonObject>
        get() = raw["outputs"].obj()?.mapNotNull { (k, v) -> v.obj()?.let { k to it } }?.toMap() ?: emptyMap()

    /** Status messages the server recorded, for example `execution_start` and `execution_error`. */
    public val messages: List<StatusMessage>
        get() = status?.get("messages").arr()?.mapNotNull { m ->
            val a = m.arr() ?: return@mapNotNull null
            val name = a.getOrNull(0).str() ?: return@mapNotNull null
            StatusMessage(name, a.getOrNull(1).obj() ?: EMPTY_OBJECT)
        } ?: emptyList()

    /** Every file in [outputs], in node order. Skips UI-only entries without a filename. */
    public fun files(): List<OutputFile> = outputs.flatMap { (node, out) ->
        out.flatMap { (kind, value) ->
            (value as? JsonArray)?.mapNotNull { item -> FileRef.from(item.obj())?.let { OutputFile(node, kind, it) } }
                ?: emptyList()
        }
    }

    /** Files of one kind, for example `images`. */
    public fun files(kind: String): List<OutputFile> = files().filter { it.kind == kind }

    override fun toString(): String = "HistoryEntry(promptId=$promptId, status=$statusText, completed=$completed)"

    internal companion object {
        fun from(map: JsonObject): List<HistoryEntry> =
            map.mapNotNull { (id, v) -> v.obj()?.let { HistoryEntry(id, it) } }
    }
}

/** One item in the server queue. */
public class QueueItem internal constructor(
    public val number: Double,
    public val promptId: String,
    /** The full queue tuple as the server sent it: number, prompt id, prompt, extra data, outputs. */
    public val raw: JsonArray,
) {
    override fun toString(): String = "QueueItem(number=$number, promptId=$promptId)"

    internal companion object {
        fun from(a: JsonArray?): List<QueueItem> = a?.mapNotNull { e ->
            val t = e.arr() ?: return@mapNotNull null
            val id = t.getOrNull(1).str() ?: return@mapNotNull null
            QueueItem(t.getOrNull(0).double() ?: 0.0, id, t)
        } ?: emptyList()
    }
}

/** What `/queue` returned. */
public class QueueState internal constructor(
    public val running: List<QueueItem>,
    public val pending: List<QueueItem>,
) {
    override fun toString(): String = "QueueState(running=${running.size}, pending=${pending.size})"
}

/** A compute device from `/system_stats`. Sizes are bytes. */
public class Device internal constructor(
    public val name: String,
    public val type: String,
    public val vramTotal: Long?,
    public val vramFree: Long?,
) {
    override fun toString(): String = "Device(name=$name, type=$type)"
}

/** What `/system_stats` returned. [raw] has the full response. */
public class SystemStats internal constructor(public val raw: JsonObject) {
    private val system get() = raw["system"].obj()

    public val comfyuiVersion: String? get() = system?.get("comfyui_version").str()
    public val pythonVersion: String? get() = system?.get("python_version").str()
    public val os: String? get() = system?.get("os").str()

    public val devices: List<Device>
        get() = raw["devices"].arr()?.mapNotNull { d ->
            val o = d.obj() ?: return@mapNotNull null
            Device(o["name"].str() ?: "", o["type"].str() ?: "", o["vram_total"].long(), o["vram_free"].long())
        } ?: emptyList()

    override fun toString(): String = "SystemStats(comfyuiVersion=$comfyuiVersion, devices=${devices.size})"
}

/** One entry of a history entry's status messages. */
public class StatusMessage internal constructor(
    /** Event name, for example `execution_error`. */
    public val event: String,
    public val data: JsonObject,
) {
    override fun toString(): String = "StatusMessage($event)"
}
