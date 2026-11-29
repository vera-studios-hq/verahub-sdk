package io.verahub.sdk.internal

import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * `HttpURLConnection` without a response cache or redirects. The request runs on the IO dispatcher;
 * cancelling the call ends it at once and closes its connection, and an answer read in full returns
 * it to the pool.
 *
 * `HttpURLConnection` has no switch for cookies per connection: an app that installs a
 * `CookieHandler` for the whole process has it applied here too. VeraHub's API sets no cookies.
 */
internal object UrlConnectionTransport : Transport {
  private const val TIMEOUT_MILLIS = 20_000

  override suspend fun send(request: HttpRequest): HttpResponse =
    suspendCancellableCoroutine { continuation ->
      val connection = URL(request.url).openConnection() as HttpURLConnection
      // Off the cancelling thread: `disconnect` can wait for the thread reading the answer, and a
      // cancellation handler must not block. The call ends at once either way.
      continuation.invokeOnCancellation {
        Dispatchers.IO.asExecutor().execute { connection.disconnect() }
      }
      Dispatchers.IO.asExecutor().execute {
        try {
          continuation.resume(exchange(connection, request))
        } catch (e: Throwable) {
          connection.disconnect()
          continuation.resumeWithException(e)
        }
      }
    }

  private fun exchange(connection: HttpURLConnection, request: HttpRequest): HttpResponse {
    connection.requestMethod = request.method
    connection.useCaches = false
    connection.instanceFollowRedirects = false
    connection.connectTimeout = TIMEOUT_MILLIS
    connection.readTimeout = TIMEOUT_MILLIS
    for ((name, value) in request.headers) connection.setRequestProperty(name, value)
    val body = request.body
    if (body != null) {
      // Buffered, not streamed: a streamed body makes the JDK's implementation drop the body of a
      // `401`, and with it the problem code that says the token expired.
      connection.doOutput = true
      connection.outputStream.use { it.write(body) }
    }
    val status = connection.responseCode
    val stream = if (status >= 400) connection.errorStream else connection.inputStream
    val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
    val headers =
      connection.headerFields
        .filterKeys { it != null }
        .mapValues { (_, values) -> values.joinToString(", ") }
    return HttpResponse(status, headers, bytes)
  }
}
