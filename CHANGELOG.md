# Changelog

## Unreleased

- Core calls now use the `/api` paths (`/api/prompt`, `/api/queue`, `/api/history`, `/api/view` and the rest). ComfyUI 0.50.0 deprecates the unprefixed routes and logs a warning for each one used. Every tagged ComfyUI release (0.0.1 on) serves `/api`.
- On a server or proxy that only answers the old paths, the first 404 makes the client check `/system_stats`, then it stays on the old paths. A 404 for something that's really missing costs one check when the server answers it clearly; an unclear answer (a proxy asking for auth, a login page) is checked again on the next 404. The websocket stays at `/ws`.
- `viewUrl` now returns an `/api/view` URL, or a `/view` one once the client has found a server that only answers the old paths.
- New `cancelPrompt` stops a pending or running prompt on any server. On ComfyUI 0.26.0 and newer it uses `POST /api/jobs/{id}/cancel`, which the server checks and acts on in one step, so it can't hit another prompt that started in between. Older servers get a queue delete plus an interrupt by id, only if `/api/queue` lists the prompt as running. On servers that check the id (0.26.0 on, or 0.3.57 on with the older calls) it waits for a running prompt to stop, resending the cancel meanwhile, for up to about 5s.
- Cleanup after `run` ends early now uses the same jobs cancel call when the server has it, resent while the prompt is still listed as running. Older servers get the calls described below.
- CI runs `cancelPrompt` against a real ComfyUI on both paths, runs the late queue request test on both, and fails if the server logs an unprefixed-route warning.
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
