@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.verahub.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/** What the client's own sends do when something changes or fails while they are under way. */
class BackgroundSendTest : ApiTest() {
  private val withdrawn = Consent(analytics = false, personalisation = false)

  /** A view of the first offer, queued and sent by the periodic send. */
  private suspend fun viewQueued(harness: ViewHarness) {
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(1.5)
  }

  /** Moves time on in small steps until the fake API has received [count] of `method path`. */
  private fun ViewHarness.passUntilReceived(count: Int, method: String, path: String) {
    var steps = 0
    while (api.received(method, path).size < count && steps < 200) {
      pass(0.5)
      steps += 1
    }
  }

  @Test
  fun withdrawingConsentStopsTheRetriesOfASendUnderWay() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/events", Answer.problem("internal-server-error"))
    val harness = ViewHarness(this, api = api)
    viewQueued(harness)
    harness.passUntilReceived(1, "POST", "/v1/me/events")

    harness.client.updateConsent(withdrawn)
    harness.pass(30.0)

    assertEquals(1, api.received("POST", "/v1/me/events").size)
    assertEquals(false, harness.consentsSent().last())
    harness.client.signOut()
  }

  @Test
  fun signingOutStopsTheRetriesOfASendUnderWay() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/events", Answer.problem("internal-server-error"))
    val harness = ViewHarness(this, api = api)
    viewQueued(harness)
    harness.passUntilReceived(1, "POST", "/v1/me/events")

    harness.client.signOut()
    harness.pass(30.0)

    assertEquals(1, api.received("POST", "/v1/me/events").size)
  }

  @Test
  fun aCallThatIsRetriedStopsWhenTheClientSignsOut() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories", Answer.problem("internal-server-error"))
    val client = makeClient(api)
    val call = async { runCatching { client.categories() } }
    settle()
    assertEquals(1, api.received("GET", "/v1/me/categories").size)

    client.signOut()
    pass(5.0)

    assertEquals(
      VeraHubException.Kind.SIGNED_OUT,
      (call.await().exceptionOrNull() as VeraHubException).kind,
    )
    assertEquals(1, api.received("GET", "/v1/me/categories").size)
  }

  @Test
  fun aNewerConsentReplacesOneThatIsBeingRetried() = runClientTest {
    val api = FakeApi()
    var puts = 0
    api.on("PUT", "/v1/me/consent") {
      puts += 1
      if (puts == 1) Answer.problem("internal-server-error")
      else Answer.ok("responses/replaceConsent.200")
    }
    val harness = ViewHarness(this, api = api)
    settle()
    assertEquals(1, api.received("PUT", "/v1/me/consent").size)

    harness.client.updateConsent(Consent(analytics = true, personalisation = true))
    harness.pass(3.0)

    val sent =
      api.received("PUT", "/v1/me/consent").map {
        it.bodyJson["personalisation"]!!.jsonPrimitive.boolean
      }
    // The old consent is not sent again, and the new one is sent without a pause.
    assertEquals(listOf(false, true), sent)
    harness.client.signOut()
  }

  @Test
  fun sendsPauseLongerAfterEachFailure() = runClientTest {
    val api = FakeApi()
    api.on("PUT", "/v1/me/consent", Answer.problem("internal-server-error"))
    val harness = ViewHarness(this, api = api)
    settle()

    // Each round is three attempts of the session; the second round waits 10 seconds, not 5.
    harness.pass(16.0)
    assertEquals(6, api.received("PUT", "/v1/me/consent").size)
    harness.pass(10.0)
    assertEquals(9, api.received("PUT", "/v1/me/consent").size)
    harness.client.signOut()
  }

  @Test
  fun aTokenVeraHubRefusesIsAskedForAgainAfterGrowingPauses() = runClientTest {
    val api = FakeApi()
    api.on("PUT", "/v1/me/consent", Answer.problem("user-token-invalid"))
    val token = TokenCallback("t-1")
    val client = makeClient(api, token = token)
    settle()
    assertEquals(1, api.received("PUT", "/v1/me/consent").size)

    pass(12.0)

    // At the start, after 5 seconds, and after 15 more; not every 5 seconds.
    assertEquals(2, token.calls)
    client.signOut()
  }

  @Test
  fun aBadTokenFromTheCallbackPausesTheSendsAndTheCallbackIsAskedAgain() = runClientTest {
    val api = FakeApi()
    val token = TokenCallback("t-1\n", "t-1")
    val harness = ViewHarness(this, api = api, token = token)
    settle()
    assertTrue(api.received("PUT", "/v1/me/consent").isEmpty())

    harness.pass(6.0)
    assertEquals(listOf(true), harness.consentsSent())
    viewQueued(harness)
    harness.passUntilReceived(1, "POST", "/v1/me/events")
    assertEquals(1, harness.sentViews.size)
    harness.client.signOut()
  }

  @Test
  fun aRetryAfterLongerThanThePauseIsKept() = runClientTest {
    val api = FakeApi()
    api.on(
      "PUT",
      "/v1/me/consent",
      Answer.problem("rate-limited", headers = mapOf("Retry-After" to "30")),
    )
    val harness = ViewHarness(this, api = api)
    settle()

    harness.pass(25.0)
    assertEquals(1, api.received("PUT", "/v1/me/consent").size)
    harness.pass(15.0)
    assertEquals(2, api.received("PUT", "/v1/me/consent").size)
    harness.client.signOut()
  }

  @Test
  fun aRefusedConsentStopsTheSendsUntilTheConsentChanges() = runClientTest {
    val api = FakeApi()
    var refused = true
    api.on("PUT", "/v1/me/consent") {
      if (refused) Answer.problem("user-not-found") else Answer.ok("responses/replaceConsent.200")
    }
    val harness = ViewHarness(this, api = api)
    val offers = harness.feed()
    harness.client.offerBecameVisible(offers[0])
    harness.pass(60.0)
    assertEquals(1, api.received("PUT", "/v1/me/consent").size)
    assertTrue(harness.sentViews.isEmpty())

    refused = false
    harness.client.updateConsent(Consent(analytics = true, personalisation = true))
    settle()
    assertEquals(2, api.received("PUT", "/v1/me/consent").size)
    harness.client.offerBecameVisible(offers[1])
    harness.pass(10.0)

    // The view from while the sends were stopped is gone; the one after is sent.
    assertEquals(
      listOf(mapOf("offerId" to "o-2", "feedId" to offers[1].feedId!!)),
      harness.sentViews,
    )
    harness.client.signOut()
  }

  @Test
  fun refusedViewsStopTheSendsAndAreDropped() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/events", Answer.problem("request-invalid"))
    val harness = ViewHarness(this, api = api)
    val offers = harness.feed()
    harness.client.offerBecameVisible(offers[0])
    harness.pass(10.0)
    harness.client.offerBecameVisible(offers[1])
    harness.pass(60.0)

    assertEquals(1, api.received("POST", "/v1/me/events").size)
    harness.client.signOut()
  }

  /**
   * On a scheduler of its own, which the test drives: a client that is not collected keeps its
   * periodic send, which would keep a [runClientTest] busy for good.
   */
  @Test
  fun aClientTheAppDropsWithoutSigningOutStopsItsSendsOnceCollected() {
    val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
    fun pass(seconds: Double) {
      scheduler.advanceTimeBy((seconds * 1000).toLong())
      scheduler.runCurrent()
    }
    val api = FakeApi()
    api.on("PUT", "/v1/me/consent", Answer.problem("internal-server-error"))
    var client: VeraHubClient? =
      VeraHubClient(
        VeraHubEnvironment.custom("https://publisher-api.invalid"),
        "u-1",
        setOf(BenefitKind.COUPON),
        Consent(analytics = true, personalisation = false),
        TokenCallback("t-1").callback,
        api,
        TestClock(scheduler),
        testContext,
        LogLines(),
        kotlinx.coroutines.test.StandardTestDispatcher(scheduler),
      )
    pass(30.0)
    assertTrue(api.received("PUT", "/v1/me/consent").size > 3)
    val reference = java.lang.ref.WeakReference(client)
    client = null
    // A send under way holds the client until its retries are over; time lets them end.
    var tries = 0
    while (reference.get() != null && tries++ < 50) {
      System.gc()
      pass(2.0)
    }
    assertEquals(null, reference.get(), "The client was not collected")
    pass(10.0)
    val afterCollection = api.received("PUT", "/v1/me/consent").size
    pass(600.0)
    assertEquals(afterCollection, api.received("PUT", "/v1/me/consent").size)
  }
}
