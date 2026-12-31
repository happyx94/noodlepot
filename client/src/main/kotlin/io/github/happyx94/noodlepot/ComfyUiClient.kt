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
import kotlinx.serialization.json.booleanOrNull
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
import okhttp3.ResponseBody.Companion.toResponseBody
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
        val res = exchange(postApi(listOf("prompt"), body)) { code, text -> promptError(code, text) }
        val o = parse(res).obj() ?: throw IOException("unexpected /prompt response")
        val id = o["prompt_id"].str() ?: throw IOException("/prompt response has no prompt_id")
        return QueuedPrompt(id, o["number"].double() ?: 0.0, o["node_errors"].obj() ?: EMPTY_OBJECT)
    }

    /** Running and pending items. */
    public suspend fun queue(): QueueState {
        val o = parse(exchange(getApi(listOf("queue")))).obj() ?: EMPTY_OBJECT
        return QueueState(QueueItem.from(o["queue_running"].arr()), QueueItem.from(o["queue_pending"].arr()))
    }

    /** Remove pending prompts from the queue. Running prompts are not touched; see [interrupt]. */
    public suspend fun deleteFromQueue(promptIds: List<String>) {
        exchange(postApi(listOf("queue"), buildJsonObject { put("delete", JsonArray(promptIds.map { JsonPrimitive(it) })) }))
    }

    /** Remove every pending prompt. */
    public suspend fun clearQueue() {
        exchange(postApi(listOf("queue"), buildJsonObject { put("clear", true) }))
    }

    /**
     * Stop the running prompt. With [promptId], only stops it if that prompt is the one running
     * (supported by recent servers; older ones stop whatever runs).
     */
    public suspend fun interrupt(promptId: String? = null) {
        exchange(postApi(listOf("interrupt"), buildJsonObject { if (promptId != null) put("prompt_id", promptId) }))
    }

    /**
     * Stop a prompt whether it's waiting in the queue or running, on any server version. Returns whether there was
     * anything to cancel right then: a finished or unknown id gives false, not an error.
     *
     * On ComfyUI 0.26.0 and newer it uses `POST /api/jobs/{id}/cancel`, which the server checks and acts on in one
     * step, so it can't stop another prompt that started in the meantime. On older servers it takes the prompt off
     * the queue and, if [queue] lists it as running, interrupts it by id. Servers older than 0.3.57 ignore the id on
     * `/interrupt` and stop whatever runs, so there is a small window where a prompt that just started could be hit.
     * A 404 or 405 from the jobs cancel call for a lowercase UUID prompt id switches this client to the older calls
     * for good.
     *
     * On servers that check the id (0.26.0 and newer, or 0.3.57 and newer on the older calls), a running prompt is
     * waited on: this returns once the server no longer lists it as running, resending the cancel meanwhile, since
     * ComfyUI lists a prompt as running a moment before it can be interrupted. That wait is capped at about 5s. A
     * node that doesn't check for interrupts keeps the prompt running, so the call then takes the full 5s. Older
     * servers get a single interrupt and no wait.
     *
     * True means the server took the cancel; the prompt's history shows it as interrupted when it was already
     * running. An exception doesn't mean nothing was cancelled: a later step may have failed after an earlier one
     * went through.
     */
    public suspend fun cancelPrompt(promptId: String): Boolean {
        require(promptId.isNotEmpty()) { "empty prompt id" }
        if (jobsCancel.get() != CANCEL_LEGACY) {
            try {
                val ok = cancelJob(promptId)
                jobsCancel.set(CANCEL_JOBS)
                if (ok) stopRunning(promptId) { cancelJob(promptId) }
                return ok
            } catch (e: ComfyUiException) {
                if (!jobsUnsupported(e)) throw e
                // Only a UUID is sure to fit the route; any other id (ComfyUI takes any prompt id) can miss it on a
                // server that has the call.
                if (isJobId(promptId)) jobsCancel.set(CANCEL_LEGACY)
            }
        }
        return cancelOld(promptId)
    }

    /** [cancelPrompt] for servers without the jobs cancel call. */
    private suspend fun cancelOld(id: String): Boolean {
        var q = queue()
        val pending = q.pending.any { it.promptId == id }
        var running = q.running.any { it.promptId == id }
        if (pending) {
            deleteFromQueue(listOf(id))
            // It may have started between the snapshot and the delete.
            q = queue()
            running = q.running.any { it.promptId == id }
        }
        if (!running) return pending
        interrupt(id)
        // Resending only makes sense where the server checks the id; elsewhere a resend could hit the next prompt.
        if (targetedInterrupt()) stopRunning(id) { interrupt(id) }
        return true
    }

    /** `POST /api/jobs/{id}/cancel` (ComfyUI 0.26.0+): whether the prompt was running or pending. */
    private suspend fun cancelJob(id: String): Boolean {
        val req = Request.Builder().url(url(listOf("api", "jobs", id, "cancel"))).post("{}".toRequestBody(JSON)).build()
        val o = parse(exchangeExact(req) { c, t -> httpError(c, t) }).obj()
        val v = o?.get("cancelled") ?: throw IOException("/api/jobs/$id/cancel response has no cancelled field")
        return (v as? JsonPrimitive)?.booleanOrNull
            ?: throw IOException("/api/jobs/$id/cancel response has a cancelled field that isn't true or false")
    }

    /**
     * Waits while [queue] lists the prompt as running, calling [again] every [CleanupTimings.interruptRetry], for
     * up to [CleanupTimings.call]. Errors end the wait quietly; the cancel itself already went out. [again] must
     * only act on this prompt.
     */
    private suspend fun stopRunning(id: String, again: suspend () -> Unit) {
        val t = timings
        withTimeoutOrNull(t.call) {
            if (!stillRunning(id)) return@withTimeoutOrNull
            while (true) {
                delay(t.interruptRetry)
                if (!stillRunning(id)) return@withTimeoutOrNull
                try {
                    again()
                } catch (_: IOException) {
                    // Checked again after the pause.
                }
            }
        }
    }

    private suspend fun stillRunning(id: String): Boolean = try {
        queue().running.any { it.promptId == id }
    } catch (_: IOException) {
        false
    }

    // ---- history and outputs ----

    /** Recent history, oldest first as the server lists it. [offset] skips that many of the newest entries. */
    public suspend fun history(maxItems: Int? = null, offset: Int? = null): List<HistoryEntry> {
        val q = getApi(listOf("history"), "max_items" to maxItems?.toString(), "offset" to offset?.toString())
        val o = parse(exchange(q)).obj() ?: EMPTY_OBJECT
        return HistoryEntry.from(o)
    }

    /** History for one prompt, or null if the server has none (still queued, running, or unknown). */
    public suspend fun history(promptId: String): HistoryEntry? {
        val o = parse(exchange(getApi(listOf("history", promptId)))).obj() ?: return null
        return HistoryEntry.from(o).firstOrNull { it.promptId == promptId }
    }

    public suspend fun deleteHistory(promptIds: List<String>) {
        exchange(postApi(listOf("history"), buildJsonObject { put("delete", JsonArray(promptIds.map { JsonPrimitive(it) })) }))
    }

    public suspend fun clearHistory() {
        exchange(postApi(listOf("history"), buildJsonObject { put("clear", true) }))
    }

    /** Download a file into memory. Use [download] for large files such as videos. */
    public suspend fun view(file: FileRef): ByteArray =
        withContext(Dispatchers.IO) { send(viewRequest(file)).use { it.body.bytes() } }

    /** Stream a file to [out] and return the number of bytes written. [out] is not closed. */
    public suspend fun download(file: FileRef, out: OutputStream): Long =
        withContext(Dispatchers.IO) {
            send(viewRequest(file)).use { r -> runInterruptible { r.body.byteStream().copyTo(out) } }
        }

    /**
     * The `/api/view` URL for a file, for handing to an image loader. Once this client has found a server that only
     * answers the old unprefixed paths, it's the `/view` URL instead.
     */
    public fun viewUrl(file: FileRef): HttpUrl = viewUrl(file, routes.get() == ROUTES_LEGACY)

    private fun viewUrl(file: FileRef, legacy: Boolean): HttpUrl =
        apiUrl(listOf("view"), legacy, "filename" to file.filename, "subfolder" to file.subfolder, "type" to file.type)

    private fun viewRequest(file: FileRef): (Boolean) -> Request = { legacy -> get(viewUrl(file, legacy)) }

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
        return uploaded(exchange({ legacy -> Request.Builder().url(apiUrl(listOf("upload", "image"), legacy)).post(body).build() }))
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
        return uploaded(exchange({ legacy -> Request.Builder().url(apiUrl(listOf("upload", "mask"), legacy)).post(body).build() }))
    }

    // ---- server info ----

    /** Every node class the server knows, with inputs and outputs. Large on servers with many custom nodes. */
    public suspend fun objectInfo(): JsonObject = parse(exchange(getApi(listOf("object_info")))).obj() ?: EMPTY_OBJECT

    /** One node class, or null if the server doesn't have it. */
    public suspend fun objectInfo(nodeClass: String): JsonObject? =
        parse(exchange(getApi(listOf("object_info", nodeClass)))).obj()?.get(nodeClass).obj()

    public suspend fun systemStats(): SystemStats = SystemStats(parse(exchange(getApi(listOf("system_stats")))).obj() ?: EMPTY_OBJECT)

    /** Model folder names, such as `checkpoints` and `loras`. */
    public suspend fun modelFolders(): List<String> = parse(exchange(getApi(listOf("models")))).strings()

    /** Model file names in one folder. */
    public suspend fun models(folder: String): List<String> = parse(exchange(getApi(listOf("models", folder)))).strings()

    public suspend fun embeddings(): List<String> = parse(exchange(getApi(listOf("embeddings")))).strings()

    /** Ask the server to unload models and/or free cached memory once it's idle. */
    public suspend fun free(unloadModels: Boolean = true, freeMemory: Boolean = true) {
        exchange(postApi(listOf("free"), buildJsonObject {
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
     * queue, or interrupted if it's the one running, best effort. On ComfyUI 0.26.0 and newer that's one
     * `POST /api/jobs/{id}/cancel`, resent while the prompt is still listed as running; older servers get the
     * calls below. That cleanup can delay the return by a few seconds, at most about 10s if the server stops
     * answering. On ComfyUI 0.3.57 and newer the interrupt is resent while the prompt is still listed as running,
     * since one sent the moment it starts can be dropped.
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

    // Whether the server has POST /api/jobs/{id}/cancel: CANCEL_UNKNOWN, CANCEL_JOBS or CANCEL_LEGACY.
    private val jobsCancel = AtomicInteger(CANCEL_UNKNOWN)

    /** For tests: use the older cancel calls, as on a server without the jobs API. */
    internal fun useOldCancelCalls() = jobsCancel.set(CANCEL_LEGACY)

    /** For tests: whether the jobs cancel call has worked on this server. */
    internal val usesJobsCancel: Boolean get() = jobsCancel.get() == CANCEL_JOBS

    /**
     * Uses the jobs cancel call where the server has it. Otherwise takes the prompt off the queue, and interrupts it
     * only if it's the one running. Older servers ignore prompt_id on /interrupt and stop whatever runs, so a
     * blind interrupt could hit someone else's job. When the
     * queue request may still be landing on the server, it waits a moment first and checks once more afterwards.
     * All of it stops after [CleanupTimings.budget], so a server that stops answering can't hold up the return.
     */
    private suspend fun cleanUp(id: String, queueUnsure: Boolean) {
        val t = timings
        withTimeoutOrNull(t.budget) {
            repeat(if (queueUnsure) 2 else 1) {
                if (queueUnsure) delay(t.settle)
                if (jobsCancel.get() != CANCEL_LEGACY) {
                    val ok = withTimeoutOrNull(t.call) {
                        try {
                            cancelJob(id)
                        } catch (e: ComfyUiException) {
                            if (jobsUnsupported(e) && isJobId(id)) jobsCancel.set(CANCEL_LEGACY)
                            null
                        } catch (_: IOException) {
                            null
                        }
                    }
                    if (ok != null) {
                        jobsCancel.set(CANCEL_JOBS)
                        if (ok) stopRunning(id) { cancelJob(id) }
                        return@repeat
                    }
                    // Otherwise (a timeout, a 5xx from a proxy, an older server) the older calls for this round.
                }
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

    /**
     * URL of a core route. ComfyUI has served every route under `/api` since before its first tagged release
     * (v0.0.1, August 2024), and v0.50.0 deprecates the unprefixed copies, so the prefix is used unless the server
     * turned out to only know the old paths.
     */
    private fun apiUrl(segments: List<String>, legacy: Boolean, vararg query: Pair<String, String?>): HttpUrl =
        url(if (legacy) segments else listOf("api") + segments, *query)

    private fun getApi(segments: List<String>, vararg query: Pair<String, String?>): (Boolean) -> Request =
        { legacy -> get(apiUrl(segments, legacy, *query)) }

    private fun get(url: HttpUrl): Request = Request.Builder().url(url).get().build()

    private fun postApi(segments: List<String>, json: JsonElement): (Boolean) -> Request {
        val text = json.toString()
        return { legacy -> Request.Builder().url(apiUrl(segments, legacy)).post(text.toRequestBody(JSON)).build() }
    }

    // ROUTES_UNKNOWN until a core call answers; ROUTES_API when the server answers under /api (every tagged ComfyUI
    // release does); ROUTES_LEGACY when only the old unprefixed paths work (servers from before mid 2024, or a
    // proxy that only forwards those).
    private val routes = AtomicInteger(ROUTES_UNKNOWN)

    /** Run a core-route call and return the body text; non-2xx responses throw. */
    private suspend fun exchange(
        build: (legacy: Boolean) -> Request,
        onError: (Int, String) -> ComfyUiException = { c, t -> httpError(c, t) },
    ): String = withContext(Dispatchers.IO) {
        callApi(build).use { r ->
            val text = r.body.string()
            if (!r.isSuccessful) throw onError(r.code, text)
            text
        }
    }

    /** Calls exactly [request], for routes that only exist under `/api` (the jobs API). */
    private suspend fun exchangeExact(request: Request, onError: (Int, String) -> ComfyUiException): String =
        withContext(Dispatchers.IO) {
            httpClient.newCall(request).await().use { r ->
                val text = r.body.string()
                if (!r.isSuccessful) throw onError(r.code, text)
                text
            }
        }

    /** Call on [Dispatchers.IO]. */
    private suspend fun send(build: (legacy: Boolean) -> Request): Response {
        // Callers are already on Dispatchers.IO. A withContext here could drop the response unclosed if the call is
        // cancelled right as it returns.
        val r = callApi(build)
        if (!r.isSuccessful) {
            val text = r.use { it.body.string() }
            throw httpError(r.code, text)
        }
        return r
    }

    /**
     * Runs a call to a core route; [build] makes it for the old unprefixed paths when its argument is true. A 404
     * from an `/api` path, while the client doesn't know yet which paths the server uses, makes it check with
     * `/system_stats`. On a server that only answers the old paths the request is sent again without the prefix,
     * and the answer is kept for later calls. Call on [Dispatchers.IO].
     */
    private suspend fun callApi(build: (legacy: Boolean) -> Request): Response {
        val legacy = routes.get() == ROUTES_LEGACY
        val r = httpClient.newCall(build(legacy)).await()
        if (legacy) return r
        if (r.isSuccessful) {
            routes.compareAndSet(ROUTES_UNKNOWN, ROUTES_API)
            return r
        }
        if (r.code != 404 || routes.get() == ROUTES_API) return r
        // Finish with this response before asking anything else, so a client limited to one connection per host
        // doesn't wait on itself.
        val buffered = r.use { res ->
            val bytes = try {
                res.body.source().let { src ->
                    src.request(MAX_PROBE_BODY)
                    src.buffer.readByteArray(minOf(src.buffer.size, MAX_PROBE_BODY))
                }
            } catch (_: IOException) {
                ByteArray(0)
            }
            res.newBuilder().body(bytes.toResponseBody(res.body.contentType())).build()
        }
        // Another call may have found an old server while this one was out.
        if (routes.get() != ROUTES_LEGACY && !legacyOnly()) return buffered
        return httpClient.newCall(build(true)).await()
    }

    /**
     * Whether the server answers `/system_stats` but not `/api/system_stats`. A clear answer either way is kept;
     * anything else (a network error, a 401 from a proxy, a 200 that isn't the stats object) leaves the question
     * open for the next 404.
     */
    private suspend fun legacyOnly(): Boolean {
        suspend fun probe(legacy: Boolean): Int = try {
            httpClient.newCall(get(apiUrl(listOf("system_stats"), legacy))).await().use { r ->
                if (r.isSuccessful) {
                    val ok = try {
                        Json.parseToJsonElement(r.body.string()) is JsonObject
                    } catch (_: IllegalArgumentException) {
                        false
                    }
                    if (ok) r.code else 0 // a 200 that isn't the stats object, such as a proxy login page
                } else {
                    r.code
                }
            }
        } catch (_: IOException) {
            0
        }
        val api = probe(false)
        if (api in 200..299) {
            routes.compareAndSet(ROUTES_UNKNOWN, ROUTES_API)
            return false
        }
        if (api != 404) return false
        if (probe(true) in 200..299) {
            routes.compareAndSet(ROUTES_UNKNOWN, ROUTES_LEGACY)
            return routes.get() == ROUTES_LEGACY
        }
        return false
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
        const val ROUTES_UNKNOWN = 0
        const val ROUTES_API = 1
        const val ROUTES_LEGACY = 2
        const val CANCEL_UNKNOWN = 0
        const val CANCEL_JOBS = 1
        const val CANCEL_LEGACY = 2
        const val MAX_PROBE_BODY = 64L * 1024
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

        /** Answers from servers without the jobs routes: 405 when the path matches another route, 404 otherwise. */
        fun jobsUnsupported(e: ComfyUiException) = e.statusCode == 404 || e.statusCode == 405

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

/** Matches what ComfyUI's job id check accepts: a UUID in canonical lowercase hyphenated form. */
internal fun isJobId(s: String): Boolean {
    if (s.length != 36) return false
    for ((i, ch) in s.withIndex()) {
        val ok = if (i == 8 || i == 13 || i == 18 || i == 23) ch == '-' else ch in '0'..'9' || ch in 'a'..'f'
        if (!ok) return false
    }
    return true
}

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
