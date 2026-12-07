package io.verahub.sdk

import java.io.File
import java.net.URLDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** The repository's root, which the build passes to the tests. */
val repositoryRoot: File = File(System.getProperty("verahub.root") ?: "../..")

/**
 * The publisher spec in `spec/publisher.json`, to check the requests the SDK sends: the API refuses
 * a query parameter or body field its operation does not define, a missing required one (a required
 * header included), and a value outside the schema, in headers too.
 *
 * It checks the schema keywords the spec's requests use, and the headers the operation names as
 * parameters. Not checked: `oneOf`, `const`, and type arrays.
 */
class Spec(private val document: JsonObject) {
  companion object {
    val publisher: Spec by lazy {
      Spec(
        Json.parseToJsonElement(File(repositoryRoot, "spec/publisher.json").readText()).jsonObject,
      )
    }
  }

  /** What the API would refuse in the request, one line each; empty when it conforms. */
  fun violations(
    method: String,
    rawPath: String,
    query: Map<String, List<String>>,
    body: String?,
    /** The request's headers, by name in any case. */
    headers: Map<String, String> = emptyMap(),
  ): List<String> {
    val (template, operation, pathValues) =
      operation(method, rawPath) ?: return listOf("$method $rawPath is not in the spec")
    val name = "$method $template"
    val found = mutableListOf<String>()
    val allParameters =
      (operation["parameters"] as? JsonArray ?: JsonArray(emptyList())).map { resolved(it) }
    for (parameter in allParameters.filter { it.str("in") == "path" }) {
      val key = parameter.str("name")!!
      found +=
        check(JsonPrimitive(pathValues[key] ?: ""), resolved(parameter["schema"]), "path.$key")
          .map { "$name: $it" }
    }
    for (parameter in allParameters.filter { it.str("in") == "header" }) {
      val key = parameter.str("name")!!
      val value = headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
      if (value == null) {
        if ((parameter["required"] as? JsonPrimitive)?.booleanOrNull == true) {
          found += "$name: required header $key is missing"
        }
        continue
      }
      found +=
        check(JsonPrimitive(value), resolved(parameter["schema"]), "header.$key").map {
          "$name: $it"
        }
    }
    val parameters = allParameters.filter { it.str("in") == "query" }
    for ((key, values) in query.toSortedMap()) {
      val parameter = parameters.firstOrNull { it.str("name") == key }
      if (parameter == null) {
        found += "$name: query parameter $key is not in the spec"
        continue
      }
      val schema = resolved(parameter["schema"])
      val value: JsonElement =
        if (schema.str("type") == "array") JsonArray(values.map { JsonPrimitive(it) })
        else if (values.size == 1) queryValue(values[0], schema)
        else JsonArray(values.map { JsonPrimitive(it) })
      found += check(value, schema, "query.$key").map { "$name: $it" }
    }
    for (parameter in
      parameters.filter { (it["required"] as? JsonPrimitive)?.booleanOrNull == true }) {
      val key = parameter.str("name")!!
      if (key !in query) found += "$name: required query parameter $key is missing"
    }
    val requestBody = operation["requestBody"] as? JsonObject
    if (!body.isNullOrEmpty()) {
      val schema =
        ((requestBody?.get("content") as? JsonObject)?.get("application/json") as? JsonObject)?.get(
          "schema",
        ) ?: return found + "$name: sends a body the operation does not take"
      val value =
        try {
          Json.parseToJsonElement(body)
        } catch (e: IllegalArgumentException) {
          return found + "$name: the body is not JSON"
        }
      found += check(value, resolved(schema), "body").map { "$name: $it" }
    } else if ((requestBody?.get("required") as? JsonPrimitive)?.booleanOrNull == true) {
      found += "$name: the required body is missing"
    }
    return found
  }

  /**
   * The operation of [method] whose path template matches [rawPath] segment by segment, an encoded
   * `/` staying inside its segment and a parameter never empty; a template with fewer parameters
   * wins, so a literal path is preferred over a parameter. With the parameters' values, decoded as
   * the server reads them.
   */
  private fun operation(
    method: String,
    rawPath: String,
  ): Triple<String, JsonObject, Map<String, String>>? {
    val segments = rawPath.split("/")
    val templates =
      document["paths"]!!
        .jsonObject
        .entries
        .sortedWith(compareBy({ it.key.count { c -> c == '{' } }, { it.key }))
    for ((template, item) in templates) {
      val parts = template.split("/")
      if (parts.size != segments.size) continue
      val matches =
        parts.zip(segments).all { (part, segment) ->
          if (part.startsWith("{")) segment.isNotEmpty() else part == segment
        }
      val operation = item.jsonObject[method.lowercase()] as? JsonObject
      if (!matches || operation == null) continue
      val values =
        parts
          .zip(segments)
          .filter { it.first.startsWith("{") }
          .associate { (part, segment) -> part.drop(1).dropLast(1) to decode(segment) }
      return Triple(template, operation, values)
    }
    return null
  }

  private fun resolved(node: JsonElement?): JsonObject {
    var current = node as? JsonObject ?: JsonObject(emptyMap())
    while (true) {
      val ref = current.str("\$ref") ?: return current
      var target: JsonElement = document
      for (key in ref.removePrefix("#/").split("/")) target = target.jsonObject[key]!!
      current = target.jsonObject
    }
  }

  private fun queryValue(text: String, schema: JsonObject): JsonElement =
    when (schema.str("type")) {
      "integer" -> text.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(text)
      "boolean" ->
        if (text == "true") JsonPrimitive(true)
        else if (text == "false") JsonPrimitive(false) else JsonPrimitive(text)
      else -> JsonPrimitive(text)
    }

  private fun check(value: JsonElement, schema: JsonObject, path: String): List<String> {
    val options = schema["enum"] as? JsonArray
    if (
      options != null &&
        options.none { it.jsonPrimitive.content == (value as? JsonPrimitive)?.content }
    ) {
      return listOf("$path is $value, not one of the spec's values")
    }
    return when (schema.str("type")) {
      "object" ->
        (value as? JsonObject)?.let { checkObject(it, schema, path) }
          ?: listOf("$path is not an object")
      "array" -> {
        val array = value as? JsonArray ?: return listOf("$path is not an array")
        val found = mutableListOf<String>()
        schema.int("minItems")?.let {
          if (array.size < it) found += "$path has fewer than $it items"
        }
        schema.int("maxItems")?.let {
          if (array.size > it) found += "$path has more than $it items"
        }
        val items = resolved(schema["items"])
        array.forEachIndexed { index, item -> found += check(item, items, "$path[$index]") }
        found
      }
      "string" -> {
        val primitive = value as? JsonPrimitive
        if (primitive == null || !primitive.isString) listOf("$path is not a string")
        else checkString(primitive.content, schema, path)
      }
      "boolean" -> {
        val primitive = value as? JsonPrimitive
        if (primitive == null || primitive.isString || primitive.booleanOrNull == null)
          listOf("$path is not a boolean")
        else emptyList()
      }
      "integer" -> {
        val primitive = value as? JsonPrimitive
        val number = primitive?.takeIf { !it.isString }?.longOrNull
        if (number == null) return listOf("$path is not an integer")
        schema.double("minimum")?.let { if (number < it) return listOf("$path is below $it") }
        schema.double("maximum")?.let { if (number > it) return listOf("$path is above $it") }
        emptyList()
      }
      else -> if (value is JsonNull) listOf("$path is null") else emptyList()
    }
  }

  private fun checkObject(obj: JsonObject, schema: JsonObject, path: String): List<String> {
    val found = mutableListOf<String>()
    val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
    for (key in
      (schema["required"] as? JsonArray ?: JsonArray(emptyList())).map {
        it.jsonPrimitive.content
      }) {
      if (key !in obj) found += "$path.$key is required"
    }
    val names = resolved(schema["propertyNames"])
    for ((key, value) in obj.entries.sortedBy { it.key }) {
      found += checkString(key, names, "$path property name $key")
      val property = properties[key]
      val additional = schema["additionalProperties"]
      if (property != null) {
        found += check(value, resolved(property), "$path.$key")
      } else if (additional is JsonPrimitive && additional.booleanOrNull == false) {
        found += "$path.$key is not in the schema"
      } else if (additional is JsonObject) {
        found += check(value, resolved(additional), "$path.$key")
      }
    }
    return found
  }

  private fun checkString(string: String, schema: JsonObject, path: String): List<String> {
    val found = mutableListOf<String>()
    val length = string.codePointCount(0, string.length)
    schema.int("minLength")?.let { if (length < it) found += "$path is shorter than $it" }
    schema.int("maxLength")?.let { if (length > it) found += "$path is longer than $it" }
    schema.str("pattern")?.let {
      if (!Regex(it).containsMatchIn(string)) found += "$path does not match $it"
    }
    if (
      schema.str("format") == "date-time" && io.verahub.sdk.internal.IsoDate.parse(string) == null
    ) {
      found += "$path is not a date-time"
    }
    return found
  }

  private fun decode(segment: String): String =
    try {
      URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")
    } catch (e: IllegalArgumentException) {
      segment
    }
}

private fun JsonObject.str(key: String): String? =
  (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
