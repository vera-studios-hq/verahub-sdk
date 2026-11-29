package io.verahub.sdk.internal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async

/**
 * Holds the user token in memory and asks the app's callback for one when there is none or the API
 * says it expired. Concurrent requests share one call of the callback.
 */
internal class TokenProvider(
  private val userId: String,
  private val callback: suspend (userId: String) -> String,
  private val scope: CoroutineScope,
) {
  private val lock = Any()
  private var token: String? = null
  private var pending: Deferred<Result<String>>? = null

  /** The token in memory, or a new one from the callback. */
  suspend fun current(): String {
    synchronized(lock) { token }
      ?.let {
        return it
      }
    return fetch()
  }

  /** A token other than [stale]: the one another request already fetched, or a new one. */
  suspend fun refresh(stale: String): String {
    synchronized(lock) {
      val current = token
      if (current != null && current != stale) return current
      if (current == stale) token = null
    }
    return fetch()
  }

  /** Forgets [stale], so the next request asks the callback again. */
  fun drop(stale: String) {
    synchronized(lock) { if (token == stale) token = null }
  }

  fun dropAll() {
    val cancelled =
      synchronized(lock) {
        token = null
        pending.also { pending = null }
      }
    cancelled?.cancel()
  }

  private suspend fun fetch(): String {
    val task =
      synchronized(lock) {
        pending
          // The outcome as a value, so the callback's own exception is rethrown as it was thrown:
          // `await` may rethrow a copy of an exception, with the stack trace recovered.
          ?: scope
            .async(start = CoroutineStart.LAZY) {
              val self = coroutineContext[Job]
              // A failed call is shared with the requests waiting for it, never with later ones.
              runCatching { callback(userId) }
                .onFailure { synchronized(lock) { if (pending === self) pending = null } }
            }
            .also { pending = it }
      }
    task.start()
    val fetched = task.await().getOrThrow()
    synchronized(lock) {
      if (pending === task) {
        token = fetched
        pending = null
      }
    }
    return fetched
  }
}
