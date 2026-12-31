# noodlepot

Kotlin client for the [ComfyUI](https://github.com/Comfy-Org/ComfyUI) server API. Queue a workflow, follow its progress over the websocket, then download the outputs. Built on OkHttp, coroutines and kotlinx.serialization. Works on the JVM and Android.

Unofficial. Not affiliated with or endorsed by Comfy Org.

```kotlin
implementation("io.github.happyx94:noodlepot:0.1.0")
```

## Run a workflow

Export the workflow from ComfyUI with **Workflow > Export (API)**. The regular save format is for the editor and the server won't run it.

```kotlin
val comfy = ComfyUiClient("http://127.0.0.1:8188")

val workflow = Workflow.parse(File("workflow_api.json").readText())
    .withInput("6", "text", "a lighthouse at dusk, oil painting")
    .withInput("3", "seed", 42)

val result = comfy.run(workflow) { event ->
    if (event is ComfyEvent.Progress) println("${event.node}: ${event.value}/${event.max}")
}

for (out in result.files("images")) {
    File(out.file.filename).writeBytes(comfy.view(out.file))
}
```

`run` opens its own websocket, queues the prompt, waits for it to finish and returns the history entry. If the socket can't connect or drops it polls `/history` instead. It throws `PromptRejectedException` when validation fails (with the per-node errors), `ExecutionFailedException` when a node fails, `ExecutionInterruptedException` when the prompt is interrupted and `PromptLostException` if the prompt vanishes from the queue without history. All of them extend `NoodlepotException`, an `IOException`. If the call ends early (cancelled, or your callback throws) the prompt is removed from the queue, or interrupted if it's the one running. That cleanup takes at most about 10s, and if the queue request itself was cut off it checks twice (at about 0.3s and again at about 0.6s or later) in case the prompt still lands. Bound the wait with `withTimeout`.

Node ids are strings from the exported file. When you don't want to hard-code them, `findByClass("KSampler")` and `findByTitle("Positive")` look them up. Titles come from `_meta.title`, so renaming a node in the editor gives it a stable handle.

## Images in

```kotlin
val ref = comfy.uploadImage(File("cat.png").readBytes(), "cat.png")
val w = workflow.withInput("10", "image", ref.inputPath)   // a LoadImage node
```

The server can rename the upload when a file with that name exists, so use the returned ref. `inputPath` includes the subfolder when there is one. `uploadMask` uploads a mask for an image already on the server; if that image doesn't exist the server still answers 200 but writes nothing.

## Events

`events()` is a cold `Flow<ComfyEvent>` that opens a socket when collection starts and closes it when collection stops. The server keeps one socket per client id and a second one silently takes over, so collect it once per `ComfyUiClient`. `run` uses a separate id and doesn't clash. New event types may show up in minor releases, so keep an `else` branch.

```kotlin
comfy.events().collect { e ->
    when (e) {
        is ComfyEvent.Executing -> println("running node ${e.node}")
        is ComfyEvent.Preview -> showPreview(e.bytes, e.mimeType)
        is ComfyEvent.ExecutionError -> println(e.exceptionMessage)
        else -> {}
    }
}
```

The server sends prompt events to the socket whose client id queued the prompt. Prompts queued through the same `ComfyUiClient` (or one with the same `clientId`) show up there. Messages the library doesn't model yet arrive as `ComfyEvent.Unknown` with the raw data.

## Cancel a prompt

```kotlin
val stopped = comfy.cancelPrompt(promptId)
```

`cancelPrompt` stops a prompt whether it's pending or running, and returns false when there was nothing to cancel (finished or unknown id). On ComfyUI 0.26.0 and newer it uses `POST /api/jobs/{id}/cancel`, which the server checks and acts on in one step. Older servers get a queue delete and, only if the prompt is listed as running, an interrupt by id. When the server checks the id (0.26.0 on, or 0.3.57 on with the older calls) it waits up to about 5s for a running prompt to stop, resending the cancel meanwhile. Use lowercase UUIDs as prompt ids (the default) so the client can tell when a server has no jobs API.

## Other calls

| Call | Endpoint |
| --- | --- |
| `queuePrompt(workflow)` | `POST /api/prompt` |
| `queue()`, `deleteFromQueue(ids)`, `clearQueue()` | `/api/queue` |
| `interrupt(promptId)` | `POST /api/interrupt` |
| `cancelPrompt(promptId)` | `POST /api/jobs/{id}/cancel`, or the queue and interrupt calls |
| `history(maxItems)`, `history(promptId)`, `deleteHistory(ids)`, `clearHistory()` | `/api/history` |
| `view(file)`, `download(file, out)`, `viewUrl(file)` | `GET /api/view` |
| `uploadImage(...)`, `uploadMask(...)` | `/api/upload/image`, `/api/upload/mask` |
| `objectInfo()`, `objectInfo(nodeClass)` | `/api/object_info` |
| `systemStats()` | `/api/system_stats` |
| `modelFolders()`, `models(folder)`, `embeddings()` | `/api/models`, `/api/embeddings` |
| `free(unloadModels, freeMemory)` | `POST /api/free` |

Every tagged ComfyUI release serves these under `/api`, and 0.50.0 deprecates the unprefixed copies. If a server or proxy only answers the old paths, the first 404 makes the client check `/system_stats`, and from then on it uses the old paths (`viewUrl` too). The websocket stays at `/ws`.

Responses that vary a lot between servers and custom nodes (`objectInfo`, history `raw`, node outputs) are returned as kotlinx.serialization `JsonObject`s instead of fixed classes.

## Auth and proxies

ComfyUI has no auth of its own. If yours sits behind a reverse proxy that needs a header, pass an `OkHttpClient` with an interceptor:

```kotlin
val http = OkHttpClient.Builder()
    .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer $token").build()) }
    .build()
val comfy = ComfyUiClient("https://example.com/comfy", http)
```

A path prefix in the base URL is kept for every call, including the websocket. OkHttp drops `Authorization` when a redirect goes to another host, but not other headers, so turn off redirects (`followRedirects(false)`) if you send something else.

OkHttp's default read timeout is 10 seconds. `/object_info` on a server with many custom nodes, or validating a large prompt, can take longer, so raise it on the client you pass in if needed.

## Compatibility

- JVM 11+ and Android. Built with Kotlin 2.4, so Kotlin callers need 2.3 or newer.
- Tested in CI against ComfyUI v0.50.0 running on CPU: upload, run, websocket events, download, a rejected prompt and cancelling on both the jobs API and the older calls.

## Other languages

| Language | Library |
| --- | --- |
| Go | [noodlewok](https://github.com/happyx94/noodlewok) |
| Swift | [noodleladle](https://github.com/happyx94/noodleladle) |
| Rust | [noodlebowl](https://github.com/happyx94/noodlebowl) |

## License

Apache-2.0. ComfyUI is a trademark of Comfy Org.
