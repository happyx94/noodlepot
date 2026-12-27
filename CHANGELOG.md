# Changelog

## Unreleased

- Cleanup after `run` ends early now interrupts the prompt only if it's the one running. Before, it always sent an interrupt, and servers older than ComfyUI 0.3.57 ignore the prompt id and stop whatever runs, so cancelling a pending prompt could stop someone else's job.
- Cancelling a run right as its prompt starts now stops it. ComfyUI lists a prompt as running a moment before it can be interrupted, so on 0.3.57 and newer the interrupt is resent while the prompt is still listed as running, for up to 5s.
- If the queue request failed or was cancelled before its answer came back, cleanup checks for the prompt at about 0.3s and again at about 0.6s, so one that reaches the server late is still removed. A 4xx answer gets one quick pass, since the request was turned away.
- Cleanup can now take up to about 10s when the server stops answering (was 5s), to make room for the checks above.
- `onEvent` is no longer called for an event that was already buffered when the run was cancelled.
- CI runs new integration tests against a real ComfyUI for cancelling a running prompt and for a queue request that lands after the run was cancelled.

## 0.1.0

First release.

- `ComfyUiClient`: queue, run and wait, queue and history management, interrupt, `/view` downloads, image and mask uploads, `object_info`, `system_stats`, models and `free`.
- `ComfyEvent` websocket events as a `Flow`, including binary previews and progress text.
- `Workflow` for API-format workflows with immutable input edits and lookup by class or title.
