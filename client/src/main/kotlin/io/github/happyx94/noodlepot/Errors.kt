package io.github.happyx94.noodlepot

import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** The server answered with an error status. [body] is the start of the response body. */
public open class ComfyUiException(
    public val statusCode: Int,
    message: String,
    public val body: String,
) : IOException(message)

/**
 * `/prompt` refused the workflow, usually because it failed validation (a missing model, a bad input value,
 * an unknown node class). [nodeErrors] maps node id to its errors as the server sent them.
 */
public class PromptRejectedException(
    statusCode: Int,
    /** Error type, for example `prompt_outputs_failed_validation` or `invalid_prompt`. */
    public val errorType: String?,
    public val errorMessage: String,
    public val details: String?,
    public val nodeErrors: JsonObject,
    body: String,
) : ComfyUiException(statusCode, buildString {
    append("prompt rejected: ").append(errorMessage)
    if (!details.isNullOrBlank()) append(": ").append(details)
    if (nodeErrors.isNotEmpty()) append(" (nodes ").append(nodeErrors.keys.joinToString()).append(")")
}, body)

/** A queued prompt failed while it ran. */
public class ExecutionFailedException(
    public val promptId: String,
    public val nodeId: String?,
    public val nodeType: String?,
    public val exceptionType: String?,
    public val exceptionMessage: String?,
    public val traceback: List<String>,
) : IOException(buildString {
    append("prompt ").append(promptId).append(" failed")
    if (nodeId != null) append(" at node ").append(nodeId)
    if (nodeType != null) append(" (").append(nodeType).append(")")
    if (!exceptionMessage.isNullOrBlank()) append(": ").append(exceptionMessage.trim())
})

/** A queued prompt was interrupted before it finished, by [ComfyUiClient.interrupt] or someone else. */
public class ExecutionInterruptedException(
    public val promptId: String,
    public val nodeId: String?,
) : IOException("prompt $promptId was interrupted" + (nodeId?.let { " at node $it" } ?: ""))
