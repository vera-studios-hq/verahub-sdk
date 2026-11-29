package io.verahub.sdk.preview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * The preview's paging, on lists longer than the sample's, against the API's rules: up to `limit`
 * items (50 without one), continued after the cursor's last item.
 */
class SamplePagesTest {
  private fun item(id: String) = JsonObject(mapOf("id" to JsonPrimitive(id)))

  private val items = (1..51).map { item("i-$it") }
  private val id: (JsonObject) -> String? = { it["id"]?.jsonPrimitive?.content }

  private fun ids(page: List<JsonObject>) = page.mapNotNull(id)

  private fun query(limit: Int? = null, cursor: String? = null) =
    listOfNotNull(limit?.let { "limit" to it.toString() }, cursor?.let { "cursor" to it })

  @Test
  fun withoutALimitAPageHolds50() {
    val first = assertNotNull(SamplePages.page(items, "l", id, query()))
    assertEquals(50, first.first.size)
    assertEquals("l:i-50", first.second)

    val second = assertNotNull(SamplePages.page(items, "l", id, query(cursor = first.second)))
    assertEquals(listOf("i-51"), ids(second.first))
    assertNull(second.second)
  }

  @Test
  fun aChosenLimitIsKeptAndAnItemAddedAtTheTopRepeatsNone() {
    val first = assertNotNull(SamplePages.page(items, "l", id, query(limit = 2)))
    assertEquals(listOf("i-1", "i-2"), ids(first.first))

    val grown = listOf(item("new")) + items
    val second =
      assertNotNull(SamplePages.page(grown, "l", id, query(limit = 2, cursor = first.second)))
    assertEquals(listOf("i-3", "i-4"), ids(second.first))
  }

  @Test
  fun aLimitOutsideTheApisRangeIsKeptInIt() {
    val long = (1..150).map { item("i-$it") }
    for ((limit, count) in listOf(0 to 1, -1 to 1, 101 to 100, 500 to 100)) {
      assertEquals(
        count,
        SamplePages.page(long, "l", id, query(limit = limit))?.first?.size,
        "$limit",
      )
    }
  }

  @Test
  fun theListOfACursorIsWhatItContinues() {
    assertNull(SamplePages.list(query()))
    assertEquals("feed-1", SamplePages.list(query(cursor = "feed-1:i-3")))
  }

  @Test
  fun aCursorOfAnotherListOrOfNoItemIsRefused() {
    for (cursor in listOf("other:i-3", "l:gone", "garbage")) {
      assertNull(SamplePages.page(items, "l", id, query(cursor = cursor)), cursor)
    }
  }
}
