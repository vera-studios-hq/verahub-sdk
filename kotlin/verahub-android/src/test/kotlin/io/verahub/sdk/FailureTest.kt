package io.verahub.sdk

import io.verahub.sdk.VeraHubException.Kind
import io.verahub.sdk.internal.SystemClock
import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.UnknownServiceException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** How the client fails when the connection or the token callback does. */
class FailureTest : ApiTest() {
  /**
   * On real threads: requests that find the token expired at the same moment share one refresh,
   * also when one of them clears the stale token just as another finishes its call. A race can only
   * be missed, never reported falsely, so it runs many rounds.
   */
  @Test
  fun concurrentRequestsOnManyThreadsShareOneRefresh() = runBlocking {
    repeat(300) { round ->
      val api = usersApi(mapOf("old" to "user-a", "new" to "user-a"), expired = setOf("old"))
      val token = TokenCallback("old", "new")
      val client =
        VeraHubClient(
          VeraHubEnvironment.custom("https://publisher-api.invalid"),
          "user-a",
          setOf(BenefitKind.COUPON),
          Consent(analytics = false, personalisation = false),
          token.callback,
          api,
          SystemClock,
          testContext,
          LogLines(),
          Dispatchers.Default,
        )
      try {
        withContext(Dispatchers.Default) {
          (1..16).map { async { client.couponCodes().loadNext() } }.awaitAll()
        }
        assertEquals(2, token.calls, "round $round")
      } finally {
        client.signOut()
      }
    }
  }

  @Test
  fun aCallbackCancelledByItsOwnTimeoutFailsTheCallInsteadOfCancellingIt() = runClientTest {
    val client =
      makeClient(
        FakeApi(),
        consent = Consent(analytics = false, personalisation = false),
        tokenCallback = { withTimeout(10) { awaitCancellation() } },
      )
    val error = veraHubException { client.categories() }
    assertEquals(Kind.UNEXPECTED, error.kind)
    assertIs<kotlinx.coroutines.TimeoutCancellationException>(error.cause)
  }

  @Test
  fun aCallbackThatTimesOutIsAskedAgainForBackgroundSendsAfterGrowingPauses() = runClientTest {
    var calls = 0
    makeClient(
      FakeApi(),
      tokenCallback = {
        calls += 1
        withTimeout(10) { awaitCancellation() }
      },
    )
    settle()
    pass(12.0)
    // At the start, after 5 seconds, and after 10 more; not every 5 seconds.
    assertEquals(2, calls)
  }

  /** The failures of a connection, how often they are tried, and what the call throws. */
  @Test
  fun connectionFailuresAreRetriedWhenAnotherAttemptCanPass() = runClientTest {
    val cases =
      listOf(
        SSLException("connection reset") to (3 to Kind.NO_CONNECTION),
        IOException("unexpected end of stream") to (3 to Kind.NO_CONNECTION),
        ConnectException("refused") to (1 to Kind.NO_CONNECTION),
        SSLHandshakeException("untrusted certificate") to (1 to Kind.UNEXPECTED),
        MalformedURLException("no protocol") to (1 to Kind.UNEXPECTED),
        UnknownServiceException("cleartext not permitted") to (1 to Kind.UNEXPECTED),
      )
    for ((failure, expected) in cases) {
      val api = FakeApi()
      api.on("GET", "/v1/me/categories") { throw failure }
      val client = makeClient(api)
      val error = veraHubException { client.categories() }
      assertEquals(expected.first, api.received("GET", "/v1/me/categories").size, "$failure")
      assertEquals(expected.second, error.kind, "$failure")
      client.signOut()
    }
  }
}
