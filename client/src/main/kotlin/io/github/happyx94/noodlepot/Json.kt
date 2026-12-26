package io.github.happyx94.noodlepot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject

internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray

internal fun JsonElement?.str(): String? =
    (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

internal fun JsonElement?.long(): Long? = (this as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

internal fun JsonElement?.double(): Double? = (this as? JsonPrimitive)?.doubleOrNull

internal fun JsonElement?.int(): Int? = long()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }

internal fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

internal fun JsonElement?.strings(): List<String> = arr()?.mapNotNull { it.str() } ?: emptyList()

internal val EMPTY_OBJECT = JsonObject(emptyMap())
