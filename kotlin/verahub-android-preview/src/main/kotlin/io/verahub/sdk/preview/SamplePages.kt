package io.verahub.sdk.preview

import kotlinx.serialization.json.JsonObject

/**
 * The API's paging on a sample list: up to `limit` items (1 to 100, 50 without one) after the
 * cursor's last item. The cursor is `<list>:<id of the page's last item>`, so an item added at the
 * top between two pages repeats none, as with the API's keyset cursors.
 */
internal object SamplePages {
  /** The list a cursor continues; `null` for a first page. */
  fun list(query: List<Pair<String, String>>): String? = cursor(query)?.first

  /**
   * The page of [items] the query asks for in [list], and the next page's cursor if there is one;
   * `null` when the cursor is not one of [list] or names no item of it.
   */
  fun page(
    items: List<JsonObject>,
    list: String,
    id: (JsonObject) -> String?,
    query: List<Pair<String, String>>,
  ): Pair<List<JsonObject>, String?>? {
    var start = 0
    if (query.any { it.first == "cursor" }) {
      val cursor = cursor(query) ?: return null
      if (cursor.first != list) return null
      val index = items.indexOfFirst { id(it) == cursor.second }
      if (index < 0) return null
      start = index + 1
    }
    val asked = query.firstOrNull { it.first == "limit" }?.second?.toIntOrNull() ?: 50
    val end = start + minOf(asked.coerceIn(1, 100), items.size - start)
    val page = items.subList(start, end)
    val next = if (end < items.size) page.lastOrNull()?.let(id)?.let { "$list:$it" } else null
    return page to next
  }

  private fun cursor(query: List<Pair<String, String>>): Pair<String, String>? {
    val cursor = query.firstOrNull { it.first == "cursor" }?.second ?: return null
    val colon = cursor.lastIndexOf(':')
    if (colon < 0) return null
    return cursor.substring(0, colon) to cursor.substring(colon + 1)
  }
}
