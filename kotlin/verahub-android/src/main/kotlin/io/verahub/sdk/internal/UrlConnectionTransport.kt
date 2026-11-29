package io.verahub.sdk.internal

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * `HttpURLConnection` with nothing on disk: no response cache, no redirects. The request runs on
 * the IO dispatcher; cancelling the call closes its connection, and an answer read in full returns
 * it to the pool.
 */
internal object UrlConnectionTransport : Transport {
  private const val TIMEOUT_MILLIS = 20_000

  override suspend fun send(request: HttpRequest): HttpResponse =
    suspendCancellableCoroutine { continuation ->
      val connection = URL(request.url).openConnection() as HttpURLConnection
      continuation.invokeOnCancellation { connection.disconnect() }
      Dispatchers.IO.asExecutor().execute {
        try {
          continuation.resume(exchange(connection, request))
        } catch (e: IOException) {
          continuation.resumeWithException(e)
        } catch (e: RuntimeException) {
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
      connection.doOutput = true
      connection.setFixedLengthStreamingMode(body.size)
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
