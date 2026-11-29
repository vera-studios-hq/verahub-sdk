package io.verahub.sdk

import com.sun.net.httpserver.HttpServer
import io.verahub.sdk.internal.HttpRequest
import io.verahub.sdk.internal.UrlConnectionTransport
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The SDK's own transport against an HTTP server on the loopback interface, as the JDK implements
 * `HttpURLConnection`. Android's implementation is a different one and is not run here.
 */
class TransportTest {
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  private val url: String
    get() = "http://127.0.0.1:${server.address.port}"

  @AfterTest
  fun stop() {
    server.stop(0)
  }

  @Test
  fun aRefusedTokenOnARequestWithABodyKeepsItsProblem() = runBlocking {
    val problem = fixture("problems/user-token-expired")
    var received = ""
    server.createContext("/v1/me/consent") { exchange ->
      received = exchange.requestBody.readBytes().decodeToString()
      exchange.responseHeaders.add("Content-Type", "application/problem+json")
      // The header that makes the JDK's implementation handle the answer as an authentication.
      exchange.responseHeaders.add("WWW-Authenticate", "Bearer")
      exchange.responseHeaders.add("X-Request-Id", "req-401")
      val body = problem.toByteArray()
      exchange.sendResponseHeaders(401, body.size.toLong())
      exchange.responseBody.use { it.write(body) }
    }
    server.start()

    val response =
      UrlConnectionTransport.send(
        HttpRequest(
          "PUT",
          "$url/v1/me/consent",
          mapOf("Content-Type" to "application/json", "Authorization" to "Bearer t-1"),
          """{"analytics":true,"personalisation":false}""".toByteArray(),
        ),
      )

    assertEquals(401, response.status)
    assertEquals(problem, response.body.decodeToString())
    assertEquals("req-401", response.header("x-request-id"))
    assertEquals("""{"analytics":true,"personalisation":false}""", received)
  }

  /**
   * The call ends at once, while the server still holds its answer back. The JDK's implementation
   * closes the connection only when its read ends; Android's closes it on `disconnect`.
   */
  @Test
  fun aCancelledCallEndsAtOnce() = runBlocking {
    val arrived = CountDownLatch(1)
    val release = CountDownLatch(1)
    server.createContext("/v1/me/categories") { exchange ->
      arrived.countDown()
      release.await(10, TimeUnit.SECONDS)
      exchange.sendResponseHeaders(204, -1)
      exchange.close()
    }
    server.executor = java.util.concurrent.Executors.newCachedThreadPool()
    server.start()

    val call =
      async(kotlinx.coroutines.Dispatchers.IO) {
        UrlConnectionTransport.send(HttpRequest("GET", "$url/v1/me/categories", emptyMap(), null))
      }
    assertTrue(arrived.await(5, TimeUnit.SECONDS), "The request did not arrive")
    try {
      withTimeout(1_000) {
        call.cancel()
        call.join()
      }
      assertTrue(call.isCancelled)
    } finally {
      release.countDown()
    }
  }
}
