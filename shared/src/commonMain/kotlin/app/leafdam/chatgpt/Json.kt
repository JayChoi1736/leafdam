package app.leafdam.chatgpt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// Reads JSON from a server without trusting its shape: whatever is missing or of another type is null.

internal fun parseObject(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (e: IllegalArgumentException) {
    null
}

internal fun JsonObject.text(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

internal fun JsonObject.long(name: String): Long? = (get(name) as? JsonPrimitive)?.longOrNull

internal fun JsonObject.child(name: String): JsonObject? = get(name) as? JsonObject
