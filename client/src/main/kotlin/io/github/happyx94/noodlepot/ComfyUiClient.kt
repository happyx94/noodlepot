package io.github.happyx94.noodlepot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Client for one ComfyUI server.
 *
 * ```
 * val comfy = ComfyUiClient("http://127.0.0.1:8188")
 * val workflow = Workflow.parse(File("workflow_api.json").readText())
 *     .withInput("6", "text", "a lighthouse at dusk")
 * val result = comfy.run(workflow) { event -> println(event) }
 * for (out in result.files("images")) File(out.file.filename).writeBytes(comfy.view(out.file))
 * ```
 *
 * All calls are suspending and safe to make from any dispatcher; network and body reads run on [Dispatchers.IO].
 *
 * @param baseUrl server root, for example `http://127.0.0.1:8188`. A path prefix such as
 *   `https://example.com/comfy` works for servers behind a reverse proxy.
 * @param httpClient OkHttp client to use. Add an interceptor for auth headers your proxy needs. OkHttp drops
 *   the `Authorization` header when a redirect goes to another host, but not custom headers.
 * @param clientId websocket client id. Prompts queued by this client carry it, so the server sends their
 *   progress to this client's socket.
 */
public class ComfyUiClient @JvmOverloads constructor(
    baseUrl: String,
    private val httpClient: OkHttpClient = OkHttpClient(),
    public val clientId: String = UUID.randomUUID().toString(),
) {
    private val base: HttpUrl = baseUrl.toHttpUrlOrNull()
        ?.also { require(it.query == null && it.fragment == null) { "base URL must not have a query or fragment" } }
        ?: throw IllegalArgumentException("not an http or https URL: $baseUrl")

    // ---- prompts and queue ----

    /**
     * Queue a workflow. Returns as soon as the server accepted it; use [run] to also wait for the result.
     *
     * @param promptId id to use instead of a server-made one. Recent servers require a lowercase UUID.
     * @param front put it at the front of the queue.
     * @param extraData extra fields for `extra_data`, for example `extra_pnginfo`.
     * @param partialExecutionTargets only run these output nodes (supported by recent servers).
     * @throws PromptRejectedException if the server refused the workflow.
     */
    public suspend fun queuePrompt(
        workflow: Workflow,
        promptId: String? = null,
        front: Boolean = false,
        extraData: JsonObject? = null,
        partialExecutionTargets: List<String>? = null,
    ): QueuedPrompt = queuePrompt(workflow, promptId, front, extraData, partialExecutionTargets, clientId)

    private suspend fun queuePrompt(
        workflow: Workflow,
        promptId: String?,
        front: Boolean,
        extraData: JsonObject?,
        partialExecutionTargets: List<String>?,
        socketClientId: String,
    ): QueuedPrompt {
        val body = buildJsonObject {
            put("prompt", workflow.toJson())
            put("client_id", socketClientId)
            if (promptId != null) put("prompt_id", promptId)
            if (front) put("front", true)
            if (extraData != null) put("extra_data", extraData)
            if (partialExecutionTargets != null) {
                put("partial_execution_targets", JsonArray(partialExecutionTargets.map { JsonPrimitive(it) }))
            }
        }
        val res = exchange(post(listOf("prompt"), body)) { code, text -> promptError(code, text) }
        val o = parse(res).obj() ?: throw IOException("unexpected /prompt response")
        val id = o["prompt_id"].str() ?: throw IOException("/prompt response has no prompt_id")
        return QueuedPrompt(id, o["number"].double() ?: 0.0, o["node_errors"].obj() ?: EMPTY_OBJECT)
    }

    /** Running and pending items. */
    public suspend fun queue(): QueueState {
        val o = parse(exchange(get(listOf("queue")))).obj() ?: EMPTY_OBJECT
        return QueueState(QueueItem.from(o["queue_running"].arr()), QueueItem.from(o["queue_pending"].arr()))
    }

    /** Remove pending prompts from the queue. Running prompts are not touched; see [interrupt]. */
    public suspend fun deleteFromQueue(promptIds: List<String>) {
        exchange(post(listOf("queue"), buildJsonObject { put("delete", JsonArray(promptIds.map { JsonPrimitive(it) })) }))
    }

    /** Remove every pending prompt. */
    public suspend fun clearQueue() {
        exchange(post(listOf("queue"), buildJsonObject { put("clear", true) }))
    }

    /**
     * Stop the running prompt. With [promptId], only stops it if that prompt is the one running
     * (supported by recent servers; older ones stop whatever runs).
     */
    public suspend fun interrupt(promptId: String? = null) {
        exchange(post(listOf("interrupt"), buildJsonObject { if (promptId != null) put("prompt_id", promptId) }))
    }

    // ---- history and outputs ----

    /** Recent history, oldest first as the server lists it. [offset] skips that many of the newest entries. */
    public suspend fun history(maxItems: Int? = null, offset: Int? = null): List<HistoryEntry> {
        val q = get(listOf("history"), "max_items" to maxItems?.toString(), "offset" to offset?.toString())
        val o = parse(exchange(q)).obj() ?: EMPTY_OBJECT
        return HistoryEntry.from(o)
    }

    /** History for one prompt, or null if the server has none (still queued, running, or unknown). */
    public suspend fun history(promptId: String): HistoryEntry? {
        val o = parse(exchange(get(listOf("history", promptId)))).obj() ?: return null
        return HistoryEntry.from(o).firstOrNull { it.promptId == promptId }
    }

    public suspend fun deleteHistory(promptIds: List<String>) {
        exchange(post(listOf("history"), buildJsonObject { put("delete", JsonArray(promptIds.map { JsonPrimitive(it) })) }))
    }

    public suspend fun clearHistory() {
        exchange(post(listOf("history"), buildJsonObject { put("clear", true) }))
    }

    /** Download a file into memory. Use [download] for large files such as videos. */
    public suspend fun view(file: FileRef): ByteArray =
        withContext(Dispatchers.IO) { send(get(viewUrl(file))).use { it.body.bytes() } }

    /** Stream a file to [out] and return the number of bytes written. [out] is not closed. */
    public suspend fun download(file: FileRef, out: OutputStream): Long =
        withContext(Dispatchers.IO) {
            send(get(viewUrl(file))).use { r -> runInterruptible { r.body.byteStream().copyTo(out) } }
        }

    /** The `/view` URL for a file, for handing to an image loader. */
    public fun viewUrl(file: FileRef): HttpUrl =
        url(listOf("view"), "filename" to file.filename, "subfolder" to file.subfolder, "type" to file.type)

    // ---- uploads ----

    /**
     * Upload an image for a `LoadImage` node. Returns the name the server stored it under, which can differ
     * from [filename] when a file with that name exists and [overwrite] is false.
     */
    public suspend fun uploadImage(
        bytes: ByteArray,
        filename: String,
        subfolder: String = "",
        type: String = FileRef.INPUT,
        overwrite: Boolean = false,
    ): FileRef {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", filename, bytes.toRequestBody(mimeFor(filename).toMediaType()))
            .addFormDataPart("type", type)
            .addFormDataPart("subfolder", subfolder)
            .addFormDataPart("overwrite", overwrite.toString())
            .build()
        return uploaded(exchange(Request.Builder().url(url(listOf("upload", "image"))).post(body).build()))
    }

    /** Upload a mask and apply it to the alpha channel of [original], an image already on the server. */
    public suspend fun uploadMask(
        bytes: ByteArray,
        filename: String,
        original: FileRef,
        subfolder: String = "",
        type: String = FileRef.INPUT,
        overwrite: Boolean = false,
    ): FileRef {
        val ref = buildJsonObject {
            put("filename", original.filename)
            put("subfolder", original.subfolder)
            put("type", original.type)
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", filename, bytes.toRequestBody("image/png".toMediaType()))
            .addFormDataPart("original_ref", ref.toString())
            .addFormDataPart("type", type)
            .addFormDataPart("subfolder", subfolder)
            .addFormDataPart("overwrite", overwrite.toString())
            .build()
        return uploaded(exchange(Request.Builder().url(url(listOf("upload", "mask"))).post(body).build()))
    }

    // ---- server info ----

    /** Every node class the server knows, with inputs and outputs. Large on servers with many custom nodes. */
    public suspend fun objectInfo(): JsonObject = parse(exchange(get(listOf("object_info")))).obj() ?: EMPTY_OBJECT

    /** One node class, or null if the server doesn't have it. */
    public suspend fun objectInfo(nodeClass: String): JsonObject? =
        parse(exchange(get(listOf("object_info", nodeClass)))).obj()?.get(nodeClass).obj()

    public suspend fun systemStats(): SystemStats = SystemStats(parse(exchange(get(listOf("system_stats")))).obj() ?: EMPTY_OBJECT)

    /** Model folder names, such as `checkpoints` and `loras`. */
    public suspend fun modelFolders(): List<String> = parse(exchange(get(listOf("models")))).strings()

    /** Model file names in one folder. */
    public suspend fun models(folder: String): List<String> = parse(exchange(get(listOf("models", folder)))).strings()

    public suspend fun embeddings(): List<String> = parse(exchange(get(listOf("embeddings")))).strings()

    /** Ask the server to unload models and/or free cached memory once it's idle. */
    public suspend fun free(unloadModels: Boolean = true, freeMemory: Boolean = true) {
        exchange(post(listOf("free"), buildJsonObject {
            put("unload_models", unloadModels)
            put("free_memory", freeMemory)
        }))
    }

    // ---- websocket ----

    /**
     * Websocket events for this [clientId]. The socket opens when collection starts and closes when it stops.
     * The flow ends normally if the server closes the socket and fails if the connection breaks.
     *
     * The server keeps one socket per client id: a second socket with the same id silently replaces the first,
     * which then gets no more events. Collect this once per client. [run] uses its own client id, so it doesn't
     * interfere with a collector here.
     *
     * The server sends prompt events to the socket whose client id queued the prompt, so prompts queued with
     * [queuePrompt] on this client show up here.
     */
    public fun events(): Flow<ComfyEvent> = events(clientId)

    private fun events(socketClientId: String): Flow<ComfyEvent> = callbackFlow {
        val request = Request.Builder().url(url(listOf("ws"), "clientId" to socketClientId)).build()
        val socket = socketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Ask for previews that say which prompt and node they belong to.
                webSocket.send("""{"type":"feature_flags","data":{"supports_preview_metadata":true}}""")
                trySendBlocking(ComfyEvent.Connected)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                ComfyEvent.parse(text)?.let { trySendBlocking(it) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                trySendBlocking(ComfyEvent.parse(bytes.toByteArray()))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                channel.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                channel.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.close()
                channel.close(t)
            }
        })
        awaitClose { socket.close(1000, null) }
    }

    // Pings keep half-open connections from hanging forever; the server answers them on its own.
    private val socketClient: OkHttpClient by lazy { httpClient.newBuilder().pingInterval(20, TimeUnit.SECONDS).build() }

    /**
     * Queue [workflow], wait for it to finish and return its history entry.
     *
     * Progress comes from a websocket opened for this call only. If the socket can't connect or drops, this
     * polls `/history` every [pollInterval] instead. It also checks history now and then while following the
     * socket, so a silent socket can't stall it. Wrap the call in `withTimeout` to bound the wait.
     *
     * If the call ends early (cancelled, `onEvent` threw, network error) the prompt is removed from the
     * queue, or interrupted if it's the one running, best effort. That cleanup can delay the return by a few
     * seconds, at most about 10s if the server stops answering. On ComfyUI 0.3.57 and newer the interrupt is
     * resent while the prompt is still listed as running, since one sent the moment it starts can be dropped.
     * Older servers stop whatever runs on `/interrupt`, so they get a single interrupt, and only when this
     * prompt is the one running. On those, an interrupt sent the moment the prompt starts can still be dropped,
     * and if the prompt finishes between the check and the interrupt, the next job is stopped instead.
     *
     * If the queue request failed or was cancelled before its reply came back, the server may still have the
     * prompt. Cleanup then checks for it at about 0.3s and again at about 0.6s or later, removing or
     * interrupting it each time. A 4xx answer means the server (or a proxy in front of it) turned the request
     * away, so cleanup makes one quick pass instead. A prompt that shows up in the queue after the last check
     * (a request stuck in a slow proxy, say) can still run; check [queue] or [history] with the prompt id if
     * that matters.
     *
     * @param promptId id for the prompt; a new lowercase UUID by default.
     * @param onEvent called for websocket events that belong to this prompt, plus queue status and progress
     *   text that carry no prompt id.
     * @throws PromptRejectedException if the server refused the workflow.
     * @throws ExecutionFailedException if a node failed.
     * @throws ExecutionInterruptedException if the prompt was interrupted.
     * @throws PromptLostException if the prompt disappeared from the queue without any history.
     */
    public suspend fun run(
        workflow: Workflow,
        promptId: String = UUID.randomUUID().toString(),
        front: Boolean = false,
        extraData: JsonObject? = null,
        pollInterval: Duration = 1.seconds,
        onEvent: suspend (ComfyEvent) -> Unit = {},
    ): HistoryEntry = coroutineScope {
        val socketClientId = UUID.randomUUID().toString()
        // A socket that fails to connect or drops just ends the channel; the run then polls history.
        val socket: ReceiveChannel<ComfyEvent> = events(socketClientId).catch { }.produceIn(this)
        val early = ArrayList<ComfyEvent>()
        val connected = withTimeoutOrNull(CONNECT_TIMEOUT) { awaitRegistered(socket, early) } ?: false
        if (!connected) socket.cancel()

        var queueUnsure = false
        try {
            try {
                queuePrompt(workflow, promptId, front, extraData, null, socketClientId)
            } catch (e: Throwable) {
                // The request may have reached the server even though we didn't get the answer. A 4xx is an
                // answer: the request was turned away, so there is nothing still on its way.
                // 408 is the exception: a proxy can send it after part of the request got through.
                queueUnsure = !(e is ComfyUiException && e.statusCode in 400..499 && e.statusCode != 408)
                throw e
            }
            for (e in early) {
                currentCoroutineContext().ensureActive()
                onEvent(e)
            }
            if (connected) followSocket(socket, promptId, pollInterval, onEvent)
            socket.cancel()
            awaitHistory(promptId, pollInterval)
        } catch (e: Throwable) {
            val finished = e is ExecutionFailedException || e is ExecutionInterruptedException ||
                e is PromptRejectedException || e is PromptLostException
            if (!finished) withContext(NonCancellable) { cleanUp(promptId, queueUnsure) }
            throw e
        }
    }

    /** Cleanup timings; tests shorten them. */
    @Volatile
    internal var timings: CleanupTimings = CleanupTimings()

    // 0 = not known yet, 1 = /interrupt honors prompt_id, 2 = it doesn't, or the server has no version to tell
    // (no /system_stats, or no comfyui_version in it). A network error leaves it unknown, to ask again next time.
    private val targeted = AtomicInteger(0)

    /**
     * Takes the prompt off the queue, and interrupts it only if it's the one running. Older servers ignore
     * prompt_id on /interrupt and stop whatever runs, so a blind interrupt could hit someone else's job. When the
     * queue request may still be landing on the server, it waits a moment first and checks once more afterwards.
     * All of it stops after [CleanupTimings.budget], so a server that stops answering can't hold up the return.
     */
    private suspend fun cleanUp(id: String, queueUnsure: Boolean) {
        val t = timings
        withTimeoutOrNull(t.budget) {
            repeat(if (queueUnsure) 2 else 1) {
                if (queueUnsure) delay(t.settle)
                bestEffort { deleteFromQueue(listOf(id)) }
                val running = bestEffort { queue().running.any { it.promptId == id } } ?: false
                if (running) {
                    if (targetedInterrupt()) interruptUntilStopped(id) else bestEffort { interrupt(id) }
                }
            }
        }
    }

    /**
     * Interrupts the prompt and resends the interrupt while `/queue` still lists it as running, for up to
     * [CleanupTimings.call] in total. ComfyUI lists a prompt as running a moment before its executor picks it
     * up, and an interrupt that lands in that gap is dropped. Only for servers that honor prompt_id.
     */
    private suspend fun interruptUntilStopped(id: String) {
        val t = timings
        withTimeoutOrNull(t.call) {
            while (true) {
                try {
                    interrupt(id)
                } catch (_: IOException) {
                    // Try again after the pause if it's still running.
                }
                delay(t.interruptRetry)
                val q = try {
                    queue()
                } catch (_: IOException) {
                    break
                }
                if (q.running.none { it.promptId == id }) break
            }
        }
    }

    /**
     * Whether the server honors prompt_id on /interrupt, from its version in /system_stats. An unknown or
     * unreadable version counts as no. An answer, or a 4xx for /system_stats itself, is remembered.
     */
    private suspend fun targetedInterrupt(): Boolean {
        when (targeted.get()) {
            1 -> return true
            2 -> return false
        }
        val stats = withTimeoutOrNull(timings.call) {
            try {
                systemStats()
            } catch (e: ComfyUiException) {
                if (e.statusCode in 400..499) targeted.set(2)
                null
            } catch (_: IOException) {
                null
            }
        } ?: return false
        val yes = versionAtLeast(stats.comfyuiVersion, TARGETED_MIN_VERSION)
        targeted.set(if (yes) 1 else 2)
        return yes
    }

    /** Runs one cleanup call with its own time limit. Null if it failed or timed out. */
    private suspend fun <T : Any> bestEffort(block: suspend () -> T): T? =
        withTimeoutOrNull(timings.call) {
            try {
                block()
            } catch (_: IOException) {
                null
            }
        }

    /**
     * Waits for the server's first message. The server registers the socket under its client id before
     * sending it, so prompts queued after this reach the socket.
     */
    private suspend fun awaitRegistered(socket: ReceiveChannel<ComfyEvent>, early: MutableList<ComfyEvent>): Boolean {
        while (true) {
            val e = socket.receiveCatching().getOrNull() ?: return false
            if (e is ComfyEvent.Connected) continue
            early.add(e)
            if (e is ComfyEvent.Status) return true
        }
    }

    /**
     * Returns when the prompt finished, when history shows it done, or when the socket ended without saying
     * (the caller then polls).
     */
    private suspend fun followSocket(
        socket: ReceiveChannel<ComfyEvent>,
        id: String,
        pollInterval: Duration,
        onEvent: suspend (ComfyEvent) -> Unit,
    ) {
        val check = maxOf(SOCKET_HISTORY_CHECK, pollInterval)
        while (true) {
            val r = withTimeoutOrNull(check) { socket.receiveCatching() }
            if (r == null) {
                // Quiet for a while: make sure the prompt didn't finish without us hearing.
                val h = history(id)
                if (h != null && (h.completed || h.statusText != null)) return
                continue
            }
            val e = r.getOrNull() ?: return
            val pid = e.promptId
            if (pid != null && pid != id) continue
            if (e is ComfyEvent.Connected) continue
            // An event already buffered when the call was cancelled doesn't reach onEvent.
            currentCoroutineContext().ensureActive()
            onEvent(e)
            when (e) {
                is ComfyEvent.ExecutionSuccess -> return
                is ComfyEvent.Executing -> if (e.node == null && pid == id) return
                is ComfyEvent.ExecutionError ->
                    throw ExecutionFailedException(id, e.nodeId, e.nodeType, e.exceptionType, e.exceptionMessage, e.traceback)
                is ComfyEvent.ExecutionInterrupted -> throw ExecutionInterruptedException(id, e.nodeId)
                else -> {}
            }
        }
    }

    /** Poll until the history entry is complete. The server writes history just after it reports success. */
    private suspend fun awaitHistory(id: String, pollInterval: Duration): HistoryEntry {
        var wait = 50.milliseconds
        var missing = 0
        var polls = 0
        while (true) {
            val h = history(id)
            if (h != null && (h.completed || h.statusText != null)) {
                if (h.statusText == "error") throw failureFrom(id, h)
                return h
            }
            // Every few polls, check the prompt is still queued. Gone from both queue and history means lost.
            if (h == null && ++polls % 5 == 0) {
                val q = queue()
                val known = (q.running + q.pending).any { it.promptId == id }
                missing = if (known) 0 else missing + 1
                if (missing >= 3 && history(id) == null) throw PromptLostException(id)
            }
            delay(wait)
            wait = minOf(wait * 2, pollInterval)
        }
    }

    private fun failureFrom(id: String, h: HistoryEntry): NoodlepotException {
        for (m in h.messages) {
            val data = m.data
            if (m.event == "execution_error") {
                return ExecutionFailedException(
                    id, data["node_id"].str(), data["node_type"].str(), data["exception_type"].str(),
                    data["exception_message"].str(), data["traceback"].strings(),
                )
            }
            if (m.event == "execution_interrupted") return ExecutionInterruptedException(id, data["node_id"].str())
        }
        return ExecutionFailedException(id, null, null, null, null, emptyList())
    }

    // ---- plumbing ----

    internal fun url(segments: List<String>, vararg query: Pair<String, String?>): HttpUrl {
        val b = base.newBuilder()
        for (s in segments) b.addPathSegment(s)
        for ((k, v) in query) if (v != null) b.addQueryParameter(k, v)
        return b.build()
    }

    private fun get(segments: List<String>, vararg query: Pair<String, String?>): Request = get(url(segments, *query))

    private fun get(url: HttpUrl): Request = Request.Builder().url(url).get().build()

    private fun post(segments: List<String>, json: JsonElement): Request =
        Request.Builder().url(url(segments)).post(json.toString().toRequestBody(JSON)).build()

    /** Run a call and return the body text; non-2xx responses throw. */
    private suspend fun exchange(
        request: Request,
        onError: (Int, String) -> ComfyUiException = { c, t -> httpError(c, t) },
    ): String = withContext(Dispatchers.IO) {
        httpClient.newCall(request).await().use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) throw onError(r.code, text)
            text
        }
    }

    private suspend fun send(request: Request): Response {
        val r = httpClient.newCall(request).await()
        if (!r.isSuccessful) {
            val text = r.use { it.body.string() }
            throw httpError(r.code, text)
        }
        return r
    }

    private fun parse(text: String): JsonElement? =
        if (text.isBlank()) null else try {
            Json.parseToJsonElement(text)
        } catch (e: IllegalArgumentException) {
            throw IOException("server sent invalid JSON: ${e.message}", e)
        }

    private fun uploaded(text: String): FileRef =
        FileRef.from(parse(text).obj()) ?: throw IOException("unexpected upload response")

    private companion object {
        val JSON = "application/json".toMediaType()
        val CONNECT_TIMEOUT = 10.seconds
        val TARGETED_MIN_VERSION = intArrayOf(0, 3, 57)
        val SOCKET_HISTORY_CHECK = 10.seconds
        const val MAX_ERROR_BODY = 4000

        fun clip(text: String) = if (text.length <= MAX_ERROR_BODY) text else text.take(MAX_ERROR_BODY) + "..."

        fun httpError(code: Int, text: String): ComfyUiException {
            val msg = try {
                Json.parseToJsonElement(text).obj()?.let { o -> o["error"].obj()?.get("message").str() ?: o["error"].str() }
            } catch (_: IllegalArgumentException) {
                null
            }
            return ComfyUiException(code, "HTTP $code" + (msg?.let { ": $it" } ?: ""), clip(text))
        }

        fun promptError(code: Int, text: String): ComfyUiException {
            val o = try {
                Json.parseToJsonElement(text).obj()
            } catch (_: IllegalArgumentException) {
                null
            } ?: return httpError(code, text)
            val err = o["error"]
            val errObj = err.obj()
            if (errObj == null && err.str() == null) return httpError(code, text)
            return PromptRejectedException(
                code,
                errObj?.get("type").str(),
                errObj?.get("message").str() ?: err.str() ?: "HTTP $code",
                errObj?.get("details").str(),
                o["node_errors"].obj() ?: EMPTY_OBJECT,
                clip(text),
            )
        }

        fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }
    }
}

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }
    })
}

/**
 * How long [ComfyUiClient.run] spends cleaning up after it ends early: [call] per request, [budget] in total,
 * [settle] before each check when the queue request may still be landing, [interruptRetry] between resent
 * interrupts.
 */
internal data class CleanupTimings(
    val call: Duration = 5.seconds,
    val budget: Duration = 10.seconds,
    val settle: Duration = 300.milliseconds,
    val interruptRetry: Duration = 500.milliseconds,
)

/** Compares a "major.minor.patch" version, with an optional leading v and trailing suffix such as `-rc1`. */
@JvmSynthetic
internal fun versionAtLeast(version: String?, min: IntArray): Boolean {
    val parts = version?.trim()?.removePrefix("v")?.split(".", limit = 3) ?: return false
    if (parts.size < 2) return false
    val got = IntArray(3)
    for ((i, p) in parts.withIndex()) {
        val digits = p.takeWhile { it in '0'..'9' }
        if (digits.isEmpty()) return false
        got[i] = digits.toIntOrNull() ?: return false
    }
    for (i in 0 until 3) if (got[i] != min[i]) return got[i] > min[i]
    return true
}
