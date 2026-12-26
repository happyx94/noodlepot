package io.github.happyx94.noodlepot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A workflow in ComfyUI's API format: a map from node id to `{"class_type": ..., "inputs": {...}}`.
 *
 * Get one from ComfyUI with "Export (API)" in the workflow menu. The regular "Save" format (with
 * `nodes` and `links` arrays) is for the editor and the server won't run it; [parse] rejects it with a hint.
 *
 * Instances are immutable. The `with...` methods return a changed copy.
 */
public class Workflow private constructor(private val nodes: JsonObject) {

    /** Node ids in file order. */
    public val nodeIds: List<String> get() = nodes.keys.toList()

    /** The `class_type` of a node, or null if there is no such node. */
    public fun classType(nodeId: String): String? = nodes[nodeId].obj()?.get("class_type").str()

    /** The title the editor showed for a node (`_meta.title`), if the export kept it. */
    public fun title(nodeId: String): String? = nodes[nodeId].obj()?.get("_meta").obj()?.get("title").str()

    /** One input value of a node. Links to other nodes show up as `["nodeId", outputIndex]` arrays. */
    public fun input(nodeId: String, name: String): JsonElement? = nodes[nodeId].obj()?.get("inputs").obj()?.get(name)

    /** Ids of nodes with this `class_type`, for example `KSampler` or `SaveImage`. */
    public fun findByClass(classType: String): List<String> = nodeIds.filter { classType(it) == classType }

    /** Ids of nodes with this editor title. */
    public fun findByTitle(title: String): List<String> = nodeIds.filter { title(it) == title }

    /** Copy with one input set. Fails if the node doesn't exist. */
    public fun withInput(nodeId: String, name: String, value: JsonElement): Workflow {
        val node = nodes[nodeId].obj() ?: throw IllegalArgumentException("no node with id $nodeId")
        val inputs = node["inputs"].obj() ?: EMPTY_OBJECT
        val newNode = JsonObject(node + ("inputs" to JsonObject(inputs + (name to value))))
        return Workflow(JsonObject(nodes + (nodeId to newNode)))
    }

    public fun withInput(nodeId: String, name: String, value: String): Workflow = withInput(nodeId, name, JsonPrimitive(value))

    public fun withInput(nodeId: String, name: String, value: Number): Workflow = withInput(nodeId, name, JsonPrimitive(value))

    public fun withInput(nodeId: String, name: String, value: Boolean): Workflow = withInput(nodeId, name, JsonPrimitive(value))

    /** The JSON to send as `prompt`. */
    public fun toJson(): JsonObject = nodes

    override fun toString(): String = nodes.toString()

    override fun equals(other: Any?): Boolean = other is Workflow && other.nodes == nodes

    override fun hashCode(): Int = nodes.hashCode()

    public companion object {
        /** Parse an API-format workflow from JSON text. */
        @JvmStatic
        public fun parse(json: String): Workflow = of(
            Json.parseToJsonElement(json).obj() ?: throw IllegalArgumentException("workflow JSON must be an object"),
        )

        /** Wrap an API-format workflow object. */
        @JvmStatic
        public fun of(json: JsonObject): Workflow {
            if (json["nodes"] is kotlinx.serialization.json.JsonArray && json.containsKey("links")) {
                throw IllegalArgumentException(
                    "This is an editor workflow, not the API format. In ComfyUI use Workflow > Export (API) and load that file.",
                )
            }
            for ((id, node) in json) {
                val o = node.obj()
                require(o != null && o["class_type"].str() != null) { "node $id has no class_type; is this an API-format workflow?" }
            }
            return Workflow(json)
        }
    }
}
