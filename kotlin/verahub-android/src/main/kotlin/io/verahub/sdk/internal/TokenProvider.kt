package io.verahub.sdk.internal

import io.verahub.sdk.VeraHubException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive

/**
 * Holds the user token in memory and asks the app's callback for one when there is none or the API
 * says it expired. Concurrent requests share one call of the callback: whether a token is held and
 * whether a call is under way are decided in one step under the lock.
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
  suspend fun current(): String = obtain(stale = null)

  /** A token other than [stale]: the one another request already fetched, or a new one. */
  suspend fun refresh(stale: String): String = obtain(stale)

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

  private suspend fun obtain(stale: String?): String {
    val task =
      synchronized(lock) {
        val held = token
        if (held != null && held != stale) return held
        if (held != null) token = null
        pending ?: call().also { pending = it }
      }
    task.start()
    // The outcome is a value, so the callback's own exception is rethrown as it was thrown:
    // `await` may rethrow a copy of an exception, with its stack trace recovered.
    return task.await().getOrThrow()
  }

  /**
   * One call of the callback, called with the lock held. The call keeps its token itself, also when
   * every request waiting for it was cancelled; a failed call is shared with the requests waiting
   * for it, never with later ones.
   */
  private fun call(): Deferred<Result<String>> =
    scope.async(start = CoroutineStart.LAZY) {
      val self = coroutineContext[Job]
      val result =
        try {
          Result.success(callback(userId))
        } catch (e: CancellationException) {
          // Cancelled by `dropAll` (signing out): the waiting requests fail as signed out. A
          // cancellation the callback threw itself, such as its own timeout, is a failure of the
          // call, not a cancellation of the requests waiting for it.
          if (!isActive) throw e
          Result.failure(
            VeraHubException(
              VeraHubException.Kind.UNEXPECTED,
              "The token callback was cancelled, such as by its own timeout, without returning a token.",
              cause = e,
            ),
          )
        } catch (e: Throwable) {
          Result.failure(e)
        }
      synchronized(lock) {
        if (pending === self) {
          result.onSuccess { token = it }
          pending = null
        }
      }
      result
    }
}
