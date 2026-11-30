package io.verahub.sdk

import io.verahub.sdk.VeraHubException.Kind
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.json.jsonPrimitive

/**
 * The API as it treats tokens: each token belongs to one user, and `VeraHub-Expected-User` naming
 * someone else is refused. Each user's holdings are their own.
 */
fun usersApi(tokens: Map<String, String>, expired: Set<String> = emptySet()): FakeApi {
  val api = FakeApi()
  api.on("GET", "/v1/me/holdings") { request ->
    val token = request.token
    val owner = tokens[token] ?: return@on Answer.problem("user-token-invalid")
    if (token in expired) return@on Answer.problem("user-token-expired")
    val expected = request.header("VeraHub-Expected-User")
    if (expected != null && expected != owner) return@on Answer.problem("user-mismatch")
    Answer.okJson(holdingsPage(code = "CODE-OF-$owner"))
  }
  return api
}

fun holdingsPage(code: String): String =
  lastPage("responses/listHoldings.200").replace("ALPEN-7K4Q-92XD", code)

class SessionTest : ApiTest() {
  @Test
  fun aSecondUserNeverSeesTheFirstUsersHoldings() = runClientTest {
    val api = usersApi(mapOf("token-a" to "user-a", "token-b" to "user-b"))
    val first = makeClient(api, userId = "user-a", token = TokenCallback("token-a"))
    assertEquals("CODE-OF-user-a", first.holdings().loadNext().first().holding.coupon?.code)
    first.signOut()

    // The second user's client gets a callback that still returns the first user's token.
    val second = makeClient(api, userId = "user-b", token = TokenCallback("token-a", "token-b"))
    assertEquals(Kind.USER_MISMATCH, veraHubException { second.holdings().loadNext() }.kind)

    // Once the callback returns the right token, the second user sees their own.
    assertEquals("CODE-OF-user-b", second.holdings().loadNext().first().holding.coupon?.code)
    second.signOut()
  }

  @Test
  fun aSignedOutClientShowsNothingAndRefusesCalls() = runClientTest {
    val api = usersApi(mapOf("token-a" to "user-a"))
    val gate = CompletableDeferred<Unit>()
    api.on("GET", "/v1/me/categories") {
      gate.await()
      Answer.ok("responses/listCategories.200")
    }
    val client = makeClient(api, userId = "user-a", token = TokenCallback("token-a"))
    val pending = async { runCatching { client.categories() } }
    settle()
    assertEquals(1, api.received("GET", "/v1/me/categories").size)

    client.signOut()
    gate.complete(Unit)

    assertEquals(Kind.SIGNED_OUT, (pending.await().exceptionOrNull() as VeraHubException).kind)
    assertEquals(Kind.SIGNED_OUT, veraHubException { client.holdings().loadNext() }.kind)
  }

  @Test
  fun aCallWaitingForTheTokenWhenTheClientSignsOutFailsAsSignedOut() = runClientTest {
    val gate = CompletableDeferred<String>()
    val client =
      makeClient(
        FakeApi(),
        consent = Consent(analytics = false, personalisation = false),
        tokenCallback = { gate.await() },
      )
    val pending = async { runCatching { client.categories() } }
    settle()
    client.signOut()
    settle()
    assertEquals(Kind.SIGNED_OUT, (pending.await().exceptionOrNull() as VeraHubException).kind)
  }

  @Test
  fun concurrentFirstRequestsAskTheCallbackOnce() = runClientTest {
    val api = usersApi(mapOf("token-a" to "user-a"))
    val token = TokenCallback("token-a")
    val client = makeClient(api, userId = "user-a", token = token)

    (1..3).map { async { client.holdings().loadNext() } }.awaitAll()

    assertEquals(1, token.calls)
    client.signOut()
  }

  @Test
  fun anExpiredTokenIsRefreshedOnceAndTheRequestRetried() = runClientTest {
    val api = usersApi(mapOf("old" to "user-a", "new" to "user-a"), expired = setOf("old"))
    val token = TokenCallback("old", "new")
    val client = makeClient(api, userId = "user-a", token = token)

    assertEquals(1, client.holdings().loadNext().size)
    assertEquals(2, token.calls)
    assertEquals(listOf("old", "new"), api.received("GET", "/v1/me/holdings").map { it.token })
    client.signOut()
  }

  @Test
  fun concurrentRequestsShareOneRefresh() = runClientTest {
    val api = usersApi(mapOf("old" to "user-a", "new" to "user-a"), expired = setOf("old"))
    val token = TokenCallback("old", "new")
    val client = makeClient(api, userId = "user-a", token = token)
    client.holdings().loadNext()

    (1..2).map { async { client.holdings().loadNext() } }.awaitAll()
    assertEquals(2, token.calls)
    client.signOut()
  }

  @Test
  fun aCallbackThatKeepsReturningExpiredTokensFailsAfterOneRefresh() = runClientTest {
    val api = usersApi(mapOf("old" to "user-a"), expired = setOf("old"))
    val client = makeClient(api, userId = "user-a", token = TokenCallback("old"))
    val error = veraHubException { client.holdings().loadNext() }
    assertEquals(Kind.MISCONFIGURED, error.kind)
    assertEquals("user-token-expired", error.problemCode)
    assertEquals(2, api.received("GET", "/v1/me/holdings").size)
    client.signOut()
  }

  class BackendDown : Exception()

  @Test
  fun aCallbackErrorIsRethrownUnchanged() = runClientTest {
    val thrown = BackendDown()
    val client =
      makeClient(
        FakeApi(),
        consent = Consent(analytics = false, personalisation = false),
        tokenCallback = { throw thrown },
      )
    assertSame(thrown, assertFailsWith<BackendDown> { client.categories() })
  }

  @Test
  fun aCallbackErrorNobodyWaitedForIsNotHandedToALaterRequest() = runClientTest {
    val api = usersApi(mapOf("token-a" to "user-a"))
    val gate = CompletableDeferred<Unit>()
    var calls = 0
    val client =
      makeClient(
        api,
        userId = "user-a",
        tokenCallback = {
          calls += 1
          if (calls == 1) {
            gate.await()
            throw BackendDown()
          }
          "token-a"
        },
      )
    val first = async { runCatching { client.holdings().loadNext() } }
    settle()
    first.cancel()
    settle()
    gate.complete(Unit)
    settle()
    assertEquals(1, calls)

    assertEquals(1, client.holdings().loadNext().size)
    assertEquals(2, calls)
    client.signOut()
  }

  @Test
  fun aTokenThatCannotBeAHeaderValueIsNeverSentOrShown() = runClientTest {
    val api = usersApi(mapOf("old" to "user-a"), expired = setOf("old"))
    val log = LogLines()
    val client =
      makeClient(api, userId = "user-a", token = TokenCallback("secret-token\n"), log = log)
    val error = veraHubException { client.holdings().loadNext() }
    assertEquals(Kind.MISCONFIGURED, error.kind)
    assertTrue("secret-token" !in error.message.orEmpty(), error.message)
    assertTrue(api.received("GET", "/v1/me/holdings").isEmpty())

    val refreshed =
      makeClient(api, userId = "user-a", token = TokenCallback("old", "new-secret\r\n"), log = log)
    val refreshError = veraHubException { refreshed.holdings().loadNext() }
    assertEquals(Kind.MISCONFIGURED, refreshError.kind)
    assertTrue("new-secret" !in refreshError.message.orEmpty(), refreshError.message)
    assertEquals(1, api.received("GET", "/v1/me/holdings").size)
    pass(6.0)
    for (line in log.lines) assertTrue("secret" !in line, line)
    client.signOut()
    refreshed.signOut()
  }

  @Test
  fun aBadTokenIsNotKeptAndTheCallbackIsAskedAgain() = runClientTest {
    val api = usersApi(mapOf("token-a" to "user-a"))
    val token = TokenCallback("token-a\n", "token-a")
    val client = makeClient(api, userId = "user-a", token = token)

    assertEquals(Kind.MISCONFIGURED, veraHubException { client.holdings().loadNext() }.kind)
    assertEquals(1, client.holdings().loadNext().size)
    assertEquals(2, token.calls)
    client.signOut()
  }

  @Test
  fun anAnswerThatIsNotJsonNeverPutsItsTextInTheLogOrTheError() = runClientTest {
    val api = FakeApi()
    val truncated = "{\"coupon\":{\"code\":\"LEAKED-7K4Q\""
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer(200, truncated))
    val log = LogLines()
    val client = makeClient(api, log = log)
    val error = veraHubException { client.reveal("b-1") }
    assertEquals(Kind.UNEXPECTED, error.kind)
    assertTrue("LEAKED-7K4Q" !in error.message.orEmpty(), error.message)
    pass(6.0)
    assertTrue(log.lines.isNotEmpty())
    for (line in log.lines) assertTrue("LEAKED-7K4Q" !in line, line)
    client.signOut()
  }

  @Test
  fun theLogNamesEachRequestByThePathItWasSentTo() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers/a/b%?x é", Answer.ok("responses/getOffer.200"))
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.ok("responses/revealBenefit.200"))
    val log = LogLines()
    val client = makeClient(api, log = log)
    client.offerDetail("a/b%?x é")
    client.reveal("b-1")
    // Each segment encoded byte by byte (RFC 3986): `/` %2F, `%` %25, `?` %3F, space %20, é %C3%A9.
    val detail = "GET /v1/me/offers/a%2Fb%25%3Fx%20%C3%A9"
    assertEquals(detail, "GET " + api.received("GET", "/v1/me/offers/a/b%?x é").single().rawPath)
    assertTrue(log.lines.any { it.startsWith("$detail: 200") }, "${log.lines}")
    assertTrue(
      log.lines.any { it.startsWith("POST /v1/me/benefits/b-1/reveal: 200") },
      "${log.lines}",
    )
    for (line in log.lines) assertTrue("benefitKinds" !in line && "feedId" !in line, line)
    client.signOut()
  }

  @Test
  fun anAnswerTheSdkCannotReadIsLoggedByItsPath() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers/o-1", Answer(200, "{}"))
    val log = LogLines()
    val client = makeClient(api, log = log)
    assertEquals(Kind.UNEXPECTED, veraHubException { client.offerDetail("o-1") }.kind)
    assertTrue(
      log.lines.any { it.startsWith("GET /v1/me/offers/o-1: cannot read the answer") },
      "${log.lines}",
    )
    client.signOut()
  }

  @Test
  fun anInvalidUserIdFailsWithoutARequest() = runClientTest {
    val api = FakeApi()
    val client = makeClient(api, userId = "-starts-with-a-dash")
    assertEquals(Kind.MISCONFIGURED, veraHubException { client.categories() }.kind)
    assertTrue(api.received("GET", "/v1/me/categories").isEmpty())
    client.signOut()
  }

  @Test
  fun problemFixturesBecomeTheirErrors() = runClientTest {
    val cases =
      listOf(
        "user-token-invalid" to Kind.MISCONFIGURED,
        "user-not-found" to Kind.USER_DELETED,
        "sdk-unsupported" to Kind.SDK_UNSUPPORTED,
        "offer-not-found" to Kind.OFFER_NOT_FOUND,
        "request-invalid" to Kind.UNEXPECTED,
        "cursor-invalid" to Kind.UNEXPECTED,
        "internal-server-error" to Kind.SERVICE_UNAVAILABLE,
        "temporarily-unavailable" to Kind.SERVICE_UNAVAILABLE,
        "rate-limited" to Kind.RATE_LIMITED,
      )
    for ((code, kind) in cases) {
      val api = FakeApi()
      api.on(
        "GET",
        "/v1/me/offers/o-1",
        Answer.problem(code, headers = mapOf("X-Request-Id" to "req-x")),
      )
      val client = makeClient(api)
      // Transient problems are retried; virtual time lets the retries' waits pass.
      val error = veraHubException { client.offerDetail("o-1") }
      assertEquals(kind, error.kind, code)
      // A plain HTTP error, such as `internal-server-error`, carries no code.
      assertEquals(
        fixtureObject("problems/$code")["code"]?.jsonPrimitive?.content,
        error.problemCode,
        code,
      )
      assertEquals("req-x", error.requestId, code)
      client.signOut()
    }
  }

  @Test
  fun aTransientProblemIsRetriedAfterItsRetryAfter() = runClientTest {
    val api = FakeApi()
    val answers =
      mutableListOf(
        Answer.problem("rate-limited", headers = mapOf("Retry-After" to "2")),
        Answer.ok("responses/listCategories.200"),
      )
    api.on("GET", "/v1/me/categories") { answers.removeAt(0) }
    val client = makeClient(api)
    val call = async { client.categories() }
    settle()
    assertEquals(1, api.received("GET", "/v1/me/categories").size)

    pass(1.9)
    assertEquals(1, api.received("GET", "/v1/me/categories").size)
    pass(0.1)

    assertTrue(call.await().isNotEmpty())
    assertEquals(2, api.received("GET", "/v1/me/categories").size)
    client.signOut()
  }

  @Test
  fun aLongRetryAfterFailsAtOnce() = runClientTest {
    val api = FakeApi()
    api.on(
      "GET",
      "/v1/me/categories",
      Answer.problem("rate-limited", headers = mapOf("Retry-After" to "120")),
    )
    val client = makeClient(api)
    val error = veraHubException { client.categories() }
    assertEquals(Kind.RATE_LIMITED, error.kind)
    assertEquals(120.seconds, error.retryAfter)
    assertEquals(1, api.received("GET", "/v1/me/categories").size)
    client.signOut()
  }

  @Test
  fun aRateLimitedRevealSaysWhenToTryAgain() = runClientTest {
    // Reveals have a lower limit of their own; its `Retry-After` can be up to a minute.
    val api = FakeApi()
    api.on(
      "POST",
      "/v1/me/benefits/b-1/reveal",
      Answer.problem("rate-limited", headers = mapOf("Retry-After" to "45")),
    )
    val client = makeClient(api)
    val error = veraHubException { client.reveal("b-1") }
    assertEquals(Kind.RATE_LIMITED, error.kind)
    assertEquals("rate-limited", error.problemCode)
    // The API's detail reaches the developer: a refused credential is limited the same way.
    assertTrue(
      error.message.contains(
        fixtureObject("problems/rate-limited")["detail"]!!.jsonPrimitive.content,
      ),
    )
    assertEquals(45.seconds, error.retryAfter)
    assertEquals(1, api.received("POST", "/v1/me/benefits/b-1/reveal").size)
    client.signOut()
  }

  @Test
  fun anAbsurdRetryAfterIsCappedAtADay() = runClientTest {
    val api = FakeApi()
    api.on(
      "GET",
      "/v1/me/categories",
      Answer.problem("rate-limited", headers = mapOf("Retry-After" to "18446744073709551615")),
    )
    val client = makeClient(api)
    val error = veraHubException { client.categories() }
    assertEquals(86_400.seconds, error.retryAfter)
    assertTrue(error.toString().contains("86400"))
    client.signOut()
  }

  /**
   * `Retry-After` is whole seconds in the spec; another form is ignored, and the client waits by
   * its own backoff instead.
   */
  @Test
  fun aRetryAfterInAnotherFormIsIgnored() = runClientTest {
    for (value in listOf("5.5", "-1", "Wed, 21 Oct 2026 07:28:00 GMT")) {
      val api = FakeApi()
      api.on(
        "GET",
        "/v1/me/categories",
        Answer.problem("rate-limited", headers = mapOf("Retry-After" to value)),
      )
      val client = makeClient(api)
      val error = veraHubException { client.categories() }
      assertEquals(Kind.RATE_LIMITED, error.kind, value)
      assertNull(error.retryAfter, value)
      assertEquals(3, api.received("GET", "/v1/me/categories").size, value)
      client.signOut()
    }
  }

  @Test
  fun anErrorWithoutRetryAfterNamesNoWait() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories", Answer.problem("request-invalid"))
    val client = makeClient(api)
    assertNull(veraHubException { client.categories() }.retryAfter)
    client.signOut()
  }

  @Test
  fun withoutAConnectionTheCallFailsWithNoConnection() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories") { throw UnknownHostException("publisher-api.invalid") }
    val client = makeClient(api)
    val error = veraHubException { client.categories() }
    assertEquals(Kind.NO_CONNECTION, error.kind)
    assertIs<UnknownHostException>(error.cause)
    client.signOut()
  }

  @Test
  fun aTimeoutIsRetriedAndThenNoConnection() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories") { throw java.net.SocketTimeoutException("timed out") }
    val client = makeClient(api)
    assertEquals(Kind.NO_CONNECTION, veraHubException { client.categories() }.kind)
    assertEquals(3, api.received("GET", "/v1/me/categories").size)
    client.signOut()
  }

  @Test
  fun logsNeverContainATokenOrACode() = runClientTest {
    val api = usersApi(mapOf("secret-token" to "u-1"))
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.ok("responses/revealBenefit.200"))
    val log = LogLines()
    val client = makeClient(api, token = TokenCallback("secret-token"), log = log)
    client.holdings().loadNext()
    client.reveal("b-1")
    pass(6.0)
    assertTrue(log.lines.isNotEmpty())
    for (line in log.lines) {
      assertTrue("secret-token" !in line && "ALPEN-7K4Q-92XD" !in line && "CODE-OF" !in line, line)
    }
    client.signOut()
  }
}
