package io.verahub.sdk.internal

import io.verahub.sdk.InternalVeraHubApi
import java.time.Instant
import kotlinx.coroutines.delay

/** The value of a header, by case-insensitive name. */
private fun Map<String, String>.valueOf(name: String): String? =
  entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

/** One HTTP request as the client sends it. */
@InternalVeraHubApi
public class HttpRequest(
  public val method: String,
  /** Absolute, with the path and query percent-encoded. */
  public val url: String,
  public val headers: Map<String, String>,
  public val body: ByteArray?,
) {
  /** The value of a header, by case-insensitive name. */
  public fun header(name: String): String? = headers.valueOf(name)
}

/** One HTTP response. */
@InternalVeraHubApi
public class HttpResponse(
  public val status: Int,
  public val headers: Map<String, String>,
  public val body: ByteArray,
) {
  /** The value of a header, by case-insensitive name. */
  public fun header(name: String): String? = headers.valueOf(name)
}

/**
 * Sends one HTTP request. The client's only way to the network, so tests and the preview module can
 * answer requests themselves. A failure to reach the API throws an `IOException`.
 */
@InternalVeraHubApi
public fun interface Transport {
  public suspend fun send(request: HttpRequest): HttpResponse
}

/** The time and waiting, so tests can move time on by hand. */
@InternalVeraHubApi
public interface SdkClock {
  public fun now(): Instant

  /** Waits, or throws `CancellationException` when the coroutine is cancelled. */
  public suspend fun sleep(seconds: Double)
}

internal object SystemClock : SdkClock {
  override fun now(): Instant = Instant.now()

  override suspend fun sleep(seconds: Double) {
    delay((seconds.coerceAtLeast(0.0) * 1000).toLong())
  }
}
