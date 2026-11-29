package io.verahub.sdk

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A list the SDK loads page by page: call [loadNext] until [isComplete].
 *
 * Calls made at the same time load one page after the other, so no page is returned twice. A page
 * that failed to load is loaded again by the next call of [loadNext], unless VeraHub can no longer
 * continue the list: then every later call throws [VeraHubException.Kind.LIST_EXPIRED], and a new
 * list starts from its first page.
 */
public class PagedList<Item>
internal constructor(private val fetch: suspend (cursor: String?) -> Page<Item>) {
  internal class Page<Item>(val items: List<Item>, val next: String?)

  private val mutex = Mutex()
  private var cursor: String? = null

  /** The exception that ended the list before its last page. */
  private var expired: VeraHubException? = null

  /** Whether every page has been loaded. */
  @Volatile
  public var isComplete: Boolean = false
    private set

  /** Every item loaded so far, in order. */
  @Volatile
  public var items: List<Item> = emptyList()
    private set

  /** Loads the next page and returns its items; returns none once the list is complete. */
  public suspend fun loadNext(): List<Item> = mutex.withLock {
    if (isComplete) return emptyList()
    expired?.let { throw it }
    val page =
      try {
        fetch(cursor)
      } catch (error: VeraHubException) {
        if (error.problemCode != "cursor-invalid" || cursor == null) throw error
        val ended =
          VeraHubException(
            VeraHubException.Kind.LIST_EXPIRED,
            "VeraHub can no longer continue this list; start a new one.",
            requestId = error.requestId,
            status = error.status,
            problemCode = error.problemCode,
          )
        expired = ended
        throw ended
      }
    cursor = page.next
    items = items + page.items
    isComplete = page.next == null
    page.items
  }
}
