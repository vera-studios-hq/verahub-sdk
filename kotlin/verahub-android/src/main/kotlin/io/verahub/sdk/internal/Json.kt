package io.verahub.sdk.internal

import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** An answer that does not have the shape this SDK version reads. */
internal class WireException(message: String) : Exception(message)

/**
 * Reads the JSON of the API by hand: unknown fields are ignored, a missing or mistyped one throws.
 */
internal object JsonRead {
  fun parse(text: String): JsonElement =
    try {
      Json.parseToJsonElement(text)
    } catch (e: IllegalArgumentException) {
      throw WireException("not JSON: ${e.message}")
    }

  fun obj(element: JsonElement?, at: String): JsonObject =
    element as? JsonObject ?: throw WireException("$at is not an object")
}

internal fun JsonObject.field(key: String): JsonElement? = this[key]?.takeUnless { it is JsonNull }

internal fun JsonObject.string(key: String): String =
  stringOrNull(key) ?: throw WireException("$key is missing")

internal fun JsonObject.stringOrNull(key: String): String? {
  val value = field(key) ?: return null
  if (value !is JsonPrimitive || !value.isString) throw WireException("$key is not a string")
  return value.content
}

internal fun JsonObject.int(key: String): Int {
  val value = field(key) ?: throw WireException("$key is missing")
  if (value !is JsonPrimitive || value.isString) throw WireException("$key is not an integer")
  return value.intOrNull ?: throw WireException("$key is not an integer")
}

internal fun JsonObject.bool(key: String): Boolean {
  val value = field(key) ?: throw WireException("$key is missing")
  if (value !is JsonPrimitive || value.isString) throw WireException("$key is not a boolean")
  return value.booleanOrNull ?: throw WireException("$key is not a boolean")
}

internal fun JsonObject.obj(key: String): JsonObject =
  objOrNull(key) ?: throw WireException("$key is missing")

internal fun JsonObject.objOrNull(key: String): JsonObject? {
  val value = field(key) ?: return null
  return value as? JsonObject ?: throw WireException("$key is not an object")
}

internal fun JsonObject.array(key: String): JsonArray {
  val value = field(key) ?: throw WireException("$key is missing")
  return value as? JsonArray ?: throw WireException("$key is not an array")
}

internal fun JsonObject.instant(key: String): Instant =
  instantOrNull(key) ?: throw WireException("$key is missing")

internal fun JsonObject.instantOrNull(key: String): Instant? {
  val text = stringOrNull(key) ?: return null
  return IsoDate.parse(text) ?: throw WireException("$key is not an RFC 3339 date-time: $text")
}

/** An absolute URL, kept as the API wrote it. */
internal fun JsonObject.url(key: String): String {
  val text = string(key)
  val absolute =
    try {
      URI(text).isAbsolute
    } catch (e: java.net.URISyntaxException) {
      false
    }
  if (!absolute) throw WireException("$key is not an absolute URL")
  return text
}

internal object IsoDate {
  private val format: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
      .withZone(ZoneOffset.UTC)

  /** An RFC 3339 date-time, with or without fractional seconds, in UTC or with an offset. */
  fun parse(text: String): Instant? =
    try {
      OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant()
    } catch (e: DateTimeParseException) {
      null
    }

  /** UTC with milliseconds, as the API writes dates. */
  fun format(instant: Instant): String = format.format(instant)
}
