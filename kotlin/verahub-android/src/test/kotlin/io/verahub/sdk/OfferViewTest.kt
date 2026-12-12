package io.verahub.sdk

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A client whose offer lists are each a new feed load of two offers, on the test's virtual time.
 */
class ViewHarness(
  private val scope: TestScope,
  consent: Consent = Consent(analytics = true, personalisation = false),
  val api: FakeApi = FakeApi(),
  token: TokenCallback = TokenCallback("t-1"),
) {
  init {
    api.on("GET", "/v1/me/offers") {
      Answer.okJson(
        page(
          listOf("o-1", "o-2"),
          feedId = "feed-${UUID.randomUUID().toString().take(8)}",
          next = null,
        ),
      )
    }
  }

  val clock = TestClock(scope)
  val client: VeraHubClient = scope.makeClient(api, consent = consent, token = token, clock = clock)

  suspend fun feed(): List<Offer> = client.offers().loadNext()

  val sentViews: List<Map<String, String>>
    get() =
      api.received("POST", "/v1/me/events").flatMap { request ->
        request.bodyJson["events"]!!.jsonArray.map { event ->
          event.jsonObject["properties"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
        }
      }

  fun consentsSent(): List<Boolean> =
    api.received("PUT", "/v1/me/consent").map { it.bodyJson["analytics"]!!.jsonPrimitive.boolean }

  fun pass(seconds: Double) = scope.pass(seconds)
}

class OfferViewTest : ApiTest() {
  @Test
  fun anOfferScrolledPastInUnderASecondSendsNoView() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]

    harness.client.offerBecameVisible(offer)
    harness.pass(0.5)
    harness.client.offerBecameHidden(offer)
    harness.pass(10.0)

    assertTrue(harness.sentViews.isEmpty())
    harness.client.signOut()
  }

  @Test
  fun anOfferThatStaysSendsExactlyOneViewPerFeedLoad() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]

    repeat(3) {
      harness.client.offerBecameVisible(offer)
      harness.pass(1.5)
      harness.client.offerBecameHidden(offer)
    }
    harness.pass(6.0)

    assertEquals(listOf(mapOf("offerId" to "o-1", "feedId" to offer.feedId!!)), harness.sentViews)

    // A new feed load counts the offer once more.
    val reloaded = harness.feed()[0]
    harness.client.offerBecameVisible(reloaded)
    harness.pass(6.0)
    assertEquals(listOf(offer.feedId, reloaded.feedId), harness.sentViews.map { it["feedId"] })
    harness.client.signOut()
  }

  @Test
  fun theEventsRequestMatchesTheSpecsExample() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(6.0)

    val body = harness.api.received("POST", "/v1/me/events").first().bodyJson
    val example = fixtureObject("requests/sendEvents")
    assertEquals(example.keys, body.keys)
    val event = body["events"]!!.jsonArray[0].jsonObject
    val exampleEvent = example["events"]!!.jsonArray[0].jsonObject
    assertEquals(exampleEvent.keys, event.keys)
    assertEquals("offerViewed", event["name"]!!.jsonPrimitive.content)
    assertEquals(setOf("offerId", "feedId"), event["properties"]!!.jsonObject.keys)
    assertNotNull(
      io.verahub.sdk.internal.IsoDate.parse(event["occurredAt"]!!.jsonPrimitive.content),
    )
    harness.client.signOut()
  }

  @Test
  fun withoutAnalyticsConsentNoViewLeavesTheDevice() = runClientTest {
    val harness = ViewHarness(this, consent = Consent(analytics = false, personalisation = true))
    val offers = harness.feed()

    for (offer in offers) harness.client.offerBecameVisible(offer)
    harness.pass(20.0)

    assertTrue(harness.api.received("POST", "/v1/me/events").isEmpty())
    assertEquals(listOf(false), harness.consentsSent())
    harness.client.signOut()
  }

  @Test
  fun withdrawingConsentDropsViewsNotYetSent() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(1.5)

    harness.client.updateConsent(Consent(analytics = false, personalisation = false))
    harness.pass(10.0)

    assertTrue(harness.api.received("POST", "/v1/me/events").isEmpty())
    assertEquals(false, harness.consentsSent().last())
    harness.client.signOut()
  }

  @Test
  fun consentIsSentAtStartAndOnEachChangeOnly() = runClientTest {
    val harness = ViewHarness(this)
    settle()
    assertEquals(1, harness.api.received("PUT", "/v1/me/consent").size)
    harness.client.updateConsent(Consent(analytics = true, personalisation = false))
    harness.client.updateConsent(Consent(analytics = true, personalisation = true))
    harness.pass(11.0)

    val sent = harness.api.received("PUT", "/v1/me/consent")
    assertEquals(
      listOf(setOf("analytics", "personalisation"), setOf("analytics", "personalisation")),
      sent.map { it.bodyJson.keys },
    )
    assertEquals(true, sent.last().bodyJson["personalisation"]!!.jsonPrimitive.boolean)
    harness.client.signOut()
  }

  @Test
  fun viewsWaitForTheConsentToBeSent() = runClientTest {
    val api = FakeApi()
    var consentFails = true
    api.on("PUT", "/v1/me/consent") {
      if (consentFails) Answer.problem("internal-server-error")
      else Answer.ok("responses/replaceConsent.200")
    }
    val harness = ViewHarness(this, api = api)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(12.0)
    assertTrue(harness.sentViews.isEmpty())

    consentFails = false
    harness.pass(30.0)
    assertEquals(1, harness.sentViews.size)
    harness.client.signOut()
  }

  @Test
  fun sentAtIsStampedAtEachAttemptAndAFailingBatchIsDropped() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/events", Answer.problem("internal-server-error"))
    val harness = ViewHarness(this, api = api)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(60.0)

    val attempts = api.received("POST", "/v1/me/events")
    // Three sends of the batch, each retried by the session three times.
    assertEquals(9, attempts.size)
    val stamps = attempts.map { it.bodyJson["sentAt"]!!.jsonPrimitive.content }
    assertEquals(stamps.size, stamps.toSet().size)
    harness.client.signOut()
  }

  @Test
  fun offersNotFromAListAreNotCounted() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers/o-1", Answer.ok("responses/getOffer.200"))
    val harness = ViewHarness(this, api = api)
    val offer = harness.client.offerDetail("o-1").offer
    harness.client.offerBecameVisible(offer)
    harness.pass(10.0)
    assertTrue(harness.sentViews.isEmpty())
    harness.client.signOut()
  }

  @Test
  fun offersOpenedByIdAndFeedIdAreNotCounted() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers/o-1", Answer.ok("responses/getOffer.200"))
    val harness = ViewHarness(this, api = api)
    val offer = harness.client.offerDetail("o-1", "feed-1").offer
    harness.client.offerBecameVisible(offer)
    harness.pass(10.0)
    assertTrue(harness.sentViews.isEmpty())
    harness.client.signOut()
  }

  @Test
  fun signingOutDropsViewsAndTimers() = runClientTest {
    val harness = ViewHarness(this)
    val offers = harness.feed()
    harness.client.offerBecameVisible(offers[0])
    harness.pass(1.5)
    harness.client.offerBecameVisible(offers[1])
    harness.client.signOut()
    harness.pass(10.0)
    assertTrue(harness.sentViews.isEmpty())
  }

  @Test
  fun twentyQueuedViewsAreSentAtOnce() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers") {
      Answer.okJson(page((1..20).map { "o-$it" }, feedId = "feed-20", next = null))
    }
    val client = makeClient(api)
    settle()
    val offers = client.offers().loadNext()
    pass(5.0)
    assertTrue(api.received("POST", "/v1/me/events").isEmpty())
    for (offer in offers) client.offerBecameVisible(offer)
    // One second for the views, well before the next periodic send.
    pass(1.0)
    assertEquals(
      20,
      api.received("POST", "/v1/me/events").single().bodyJson["events"]!!.jsonArray.size,
    )
    client.signOut()
  }

  @Test
  fun goingToTheBackgroundSendsTheQueuedViewsAtOnce() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(1.5)
    assertTrue(harness.sentViews.isEmpty())

    harness.client.wentToBackground()
    settle()
    assertEquals(listOf("o-1"), harness.sentViews.map { it["offerId"] })
    harness.client.signOut()
  }

  /** A flush whose caller is cancelled before its send ran does not hold up the next flush. */
  @Test
  fun aFlushCancelledBeforeItsSendRanDoesNotBlockTheNext() = runClientTest {
    val api = FakeApi()
    val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dispatcher)
    val session =
      io.verahub.sdk.internal.Session(
        VeraHubEnvironment.custom("https://publisher-api.invalid"),
        "u-1",
        setOf(BenefitKind.COUPON),
        { "t-1" },
        api,
        TestClock(this),
        testContext,
        io.verahub.sdk.internal.Log(VeraHubLogLevel.OFF, LogLines()),
        scope,
      )
    val pipeline =
      io.verahub.sdk.internal.EventPipeline(
        session,
        Consent(analytics = true, personalisation = false),
        scope,
      )
    // Runs until it waits for its send, which is queued and not run yet; then it is cancelled.
    val first = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { pipeline.flush() }
    first.cancel()
    settle()
    assertTrue(api.received("PUT", "/v1/me/consent").isEmpty())

    pipeline.flush()
    assertEquals(1, api.received("PUT", "/v1/me/consent").size)
    scope.cancel()
  }

  @Test
  fun aSignedOutClientSendsNothingWhenTheAppGoesToTheBackground() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(1.5)
    harness.client.signOut()
    harness.client.wentToBackground()
    harness.pass(10.0)
    assertTrue(harness.sentViews.isEmpty())
  }
}

class ConsentWithdrawalTest : ApiTest() {
  @Test
  fun viewsQueuedBeforeAWithdrawalNeverLeaveAfterConsentReturns() = runClientTest {
    val harness = ViewHarness(this)
    val offers = harness.feed()
    harness.client.offerBecameVisible(offers[0])
    harness.pass(1.5)

    harness.client.updateConsent(Consent(analytics = false, personalisation = false))
    harness.client.updateConsent(Consent(analytics = true, personalisation = false))
    harness.pass(10.0)

    assertTrue(harness.sentViews.isEmpty())
    harness.client.signOut()
  }

  @Test
  fun aBatchBeingRetriedStopsAtAWithdrawalAlsoWhenConsentReturns() = runClientTest {
    val api = FakeApi()
    val gate = CompletableDeferred<Unit>()
    var calls = 0
    api.on("POST", "/v1/me/events") {
      calls += 1
      if (calls == 1) {
        gate.await()
        Answer.problem("internal-server-error")
      } else {
        Answer.noContent
      }
    }
    val harness = ViewHarness(this, api = api)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(6.0)
    assertEquals(1, calls)

    harness.client.updateConsent(Consent(analytics = false, personalisation = false))
    harness.client.updateConsent(Consent(analytics = true, personalisation = false))
    gate.complete(Unit)
    harness.pass(40.0)

    assertEquals(1, calls)
    harness.client.signOut()
  }
}

class FeedAgeTest : ApiTest() {
  @Test
  fun anOfferOfAFeedLoadOverADayOldIsNotCounted() = runClientTest {
    val harness = ViewHarness(this)
    val offer = harness.feed()[0]
    harness.clock.skip(23 * 3600.0)

    harness.client.offerBecameVisible(offer)
    harness.pass(10.0)
    assertTrue(harness.sentViews.isEmpty())
    harness.client.signOut()
  }

  @Test
  fun aQueuedViewWhoseFeedLoadAgesOutIsDropped() = runClientTest {
    val api = FakeApi()
    var failing = true
    api.on("POST", "/v1/me/events") {
      if (failing) Answer.problem("internal-server-error") else Answer.noContent
    }
    val harness = ViewHarness(this, api = api)
    val offer = harness.feed()[0]
    harness.client.offerBecameVisible(offer)
    harness.pass(8.0)
    val failedSends = api.received("POST", "/v1/me/events").size
    assertTrue(failedSends > 0)

    failing = false
    harness.clock.skip(23 * 3600.0)
    harness.pass(20.0)

    assertEquals(failedSends, api.received("POST", "/v1/me/events").size)
    harness.client.signOut()
  }
}
