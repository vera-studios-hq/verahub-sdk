@file:OptIn(InternalVeraHubApi::class, ExperimentalCoroutinesApi::class)

package io.verahub.sdk.preview

import io.verahub.sdk.BenefitKind
import io.verahub.sdk.Consent
import io.verahub.sdk.InternalVeraHubApi
import io.verahub.sdk.RevealResult
import io.verahub.sdk.RevealUnavailableReason
import io.verahub.sdk.VeraHubException
import io.verahub.sdk.internal.SdkClock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** The virtual time of the test, as the client sees it; each wait is recorded. */
class TestClock(private val scope: TestScope, private val start: Instant = Instant.now()) :
  SdkClock {
  val waits = mutableListOf<Double>()

  override fun now(): Instant = start.plusMillis(scope.testScheduler.currentTime)

  override suspend fun sleep(seconds: Double) {
    waits += seconds
    delay((seconds * 1000).toLong())
  }
}

class PreviewTest {
  private fun TestScope.preview(
    reveal: VeraHubPreviewServer.RevealBehaviour = VeraHubPreviewServer.RevealBehaviour.Succeed,
    clock: TestClock = TestClock(this),
  ): VeraHubPreviewServer =
    VeraHubPreviewServer(
      setOf(BenefitKind.COUPON),
      "preview-user",
      Consent(analytics = true, personalisation = false),
      reveal,
      Duration.ZERO,
      clock,
      StandardTestDispatcher(testScheduler),
    )

  /** [body] with a preview, signed out at the end, so its periodic send ends with the test. */
  private fun previewTest(
    reveal: VeraHubPreviewServer.RevealBehaviour = VeraHubPreviewServer.RevealBehaviour.Succeed,
    body: suspend TestScope.(VeraHubPreviewServer, TestClock) -> Unit,
  ) = runTest {
    val clock = TestClock(this)
    val preview = preview(reveal, clock)
    try {
      body(preview, clock)
    } finally {
      preview.client.signOut()
    }
  }

  @Test
  fun showsTheSampleOffersAndCategoriesWithoutABackend() = previewTest { preview, _ ->
    val client = preview.client
    val offers = client.offers().loadNext()
    assertEquals(listOf("Alpenwerk"), offers.map { it.brand.name })
    assertTrue(client.offers(category = "pets").loadNext().isEmpty())
    assertEquals(1, client.offers(category = "fashion").loadNext().size)
    assertEquals("fashion", client.categories().first().key)
    assertEquals(2, client.offerDetail(offers[0]).offer.coupons.size)
  }

  @Test
  fun codesAreVisiblyFake() = previewTest { preview, _ ->
    val couponCodes = preview.client.couponCodes().loadNext()
    assertEquals(1, couponCodes.size)
    assertTrue(couponCodes.all { it.code.startsWith("PREVIEW-") })
  }

  @Test
  fun revealGivesANewCodeOnceAndThenTheSameCode() = previewTest { preview, _ ->
    val client = preview.client
    val offer = client.offers().loadNext().first()
    val notHeld = offer.coupons[1]

    val first = client.reveal(notHeld)
    assertIs<RevealResult.Revealed>(first)
    assertTrue(first.created)
    val couponCode = first.couponCode
    assertTrue(couponCode.code.startsWith("PREVIEW-"))
    assertEquals(notHeld.id, couponCode.coupon.id)
    assertEquals(notHeld.clickOut, couponCode.clickOut)
    // A code that is the user's for good: no new one comes, before the reveal or after it.
    assertNull(couponCode.coupon.nextRevealAt)
    assertNull(client.offerDetail(offer).offer.coupons[1].nextRevealAt)
    assertEquals(RevealResult.Revealed(couponCode, created = false), client.reveal(notHeld))
    val held = client.couponCodes().loadNext()
    assertEquals(couponCode, held.first())
    assertEquals("10 % auf alles", held.first().coupon.title)
    assertEquals(couponCode, client.couponCode(couponCode.id))
    assertEquals(2, client.offerDetail(offer).couponCodes.size)
  }

  @Test
  fun aHeldCouponWhoseWaitRunsAnswersTheHeldCode() = previewTest { preview, clock ->
    val client = preview.client
    val offer = client.offers().loadNext().first()
    val held = client.couponCodes().loadNext().first()
    // The sample: the first coupon is held, and a new code comes when its waiting period ends.
    assertEquals(offer.coupons[0].id, held.coupon.id)
    val nextRevealAt = assertNotNull(client.offerDetail(offer).offer.coupons[0].nextRevealAt)
    assertTrue(nextRevealAt > clock.now())
    assertEquals(nextRevealAt, held.coupon.nextRevealAt)

    assertEquals(RevealResult.Revealed(held, created = false), client.reveal(offer.coupons[0]))
    assertEquals(1, client.couponCodes().loadNext().size)
  }

  @Test
  fun theSampleListsArePagedByTheChosenPageSize() = previewTest { preview, _ ->
    val client = preview.client
    val offer = client.offers(pageSize = 1).loadNext().first()
    client.reveal(offer.coupons[1])

    val couponCodes = client.couponCodes(pageSize = 1)
    val first = couponCodes.loadNext()
    assertEquals(false, couponCodes.isComplete)
    val second = couponCodes.loadNext()

    assertEquals(1, first.size)
    assertEquals(1, second.size)
    assertTrue(couponCodes.isComplete)
    assertEquals(offer.coupons[1].id, first[0].coupon.id)
    assertEquals(offer.coupons[0].id, second[0].coupon.id)
    assertEquals(2, client.couponCodes().loadNext().size)
  }

  @Test
  fun unknownIdsAreNotFound() = previewTest { preview, _ ->
    val client = preview.client
    assertEquals(
      VeraHubException.Kind.COUPON_NOT_FOUND,
      runCatching { client.reveal("nope") }.exceptionOrNull().let { it as VeraHubException }.kind,
    )
    assertEquals(
      VeraHubException.Kind.COUPON_CODE_NOT_FOUND,
      runCatching { client.couponCode("nope") }
        .exceptionOrNull()
        .let { it as VeraHubException }
        .kind,
    )
  }

  @Test
  fun revealCanAnswerUnavailableAndStillGivesAHeldCode() =
    previewTest(
      VeraHubPreviewServer.RevealBehaviour.Unavailable(RevealUnavailableReason.SoldOut),
    ) { preview, _ ->
      val offer = preview.client.offers().loadNext().first()
      assertEquals(
        RevealResult.Unavailable(RevealUnavailableReason.SoldOut),
        preview.client.reveal(offer.coupons[1]),
      )
      // As on a deployment, the user who holds a code of a sold-out coupon gets that code.
      val held = preview.client.couponCodes().loadNext().first()
      assertEquals(
        RevealResult.Revealed(held, created = false),
        preview.client.reveal(offer.coupons[0]),
      )
    }

  @Test
  fun revealCanAnswerAReasonTheSdkDoesNotKnow() =
    previewTest(VeraHubPreviewServer.RevealBehaviour.Unavailable(RevealUnavailableReason.Other)) {
      preview,
      _ ->
      val offer = preview.client.offers().loadNext().first()
      assertEquals(
        RevealResult.Unavailable(RevealUnavailableReason.Other),
        preview.client.reveal(offer.coupons[1]),
      )
    }

  @Test
  fun theSampleCouponsAndCodesStayCurrentWhenThePreviewRunsLater() = runTest {
    val clock = TestClock(this, Instant.parse("2028-01-15T10:00:00Z"))
    val preview = preview(clock = clock)
    val now = clock.now()
    val offer = preview.client.offers().loadNext().first()
    assertTrue(offer.coupons.mapNotNull { it.endsAt }.all { it > now })
    val held = preview.client.couponCodes().loadNext().first()
    assertTrue(held.expiresAt!! > now)
    assertTrue(held.coupon.endsAt!! > now)
    assertTrue(!held.isExpired)
    val revealed = preview.client.reveal(offer.coupons[1]).couponCode!!
    assertTrue(revealed.expiresAt!! > now)
    preview.client.signOut()
  }

  @Test
  fun revealCanBeRateLimited() =
    previewTest(VeraHubPreviewServer.RevealBehaviour.RateLimited(42.seconds)) { preview, _ ->
      val offer = preview.client.offers().loadNext().first()
      val error = rateLimited { preview.client.reveal(offer.coupons[1]) }
      assertEquals(429, error.status)
      assertEquals("rate-limited", error.problemCode)
      assertEquals(42.seconds, error.retryAfter)
      assertEquals(1, preview.client.couponCodes().loadNext().size)
    }

  @Test
  fun aShortRateLimitIsWaitedOutBeforeTheRevealThrows() =
    previewTest(VeraHubPreviewServer.RevealBehaviour.RateLimited(2500.milliseconds)) {
      preview,
      clock ->
      val offer = preview.client.offers().loadNext().first()
      assertEquals(3.seconds, rateLimited { preview.client.reveal(offer.coupons[1]) }.retryAfter)
      assertEquals(2, clock.waits.count { it == 3.0 })
    }

  @Test
  fun anOutOfRangeRetryAfterIsKeptInTheApisRange() = runTest {
    for ((retryAfter, expected) in
      listOf(
        Duration.ZERO to 1.seconds,
        (-5).seconds to 1.seconds,
        Duration.INFINITE to 1.days,
        400.days to 1.days,
      )) {
      val preview = preview(VeraHubPreviewServer.RevealBehaviour.RateLimited(retryAfter))
      val offer = preview.client.offers().loadNext().first()
      assertEquals(
        expected,
        rateLimited { preview.client.reveal(offer.coupons[1]) }.retryAfter,
        "$retryAfter",
      )
      preview.client.signOut()
    }
  }

  @Test
  fun anUnknownOfferIsNotFound() = previewTest { preview, _ ->
    try {
      preview.client.offerDetail("nope")
      fail("Expected OFFER_NOT_FOUND")
    } catch (e: VeraHubException) {
      assertEquals(VeraHubException.Kind.OFFER_NOT_FOUND, e.kind)
    }
  }

  @Test
  fun recordsTheViewsTheClientSends() = previewTest { preview, _ ->
    val offer = preview.client.offers().loadNext().first()
    preview.client.offerBecameVisible(offer)
    testScheduler.advanceTimeBy(7_000)
    testScheduler.runCurrent()
    assertEquals(listOf(offer.id), preview.sentViews.map { it.offerId })
  }

  @Test
  fun thePublicConstructorNeedsNoAndroid() {
    val preview = VeraHubPreviewServer(setOf(BenefitKind.COUPON))
    assertEquals("preview-user", preview.client.userId)
    preview.client.signOut()
  }

  private suspend fun rateLimited(body: suspend () -> Any?): VeraHubException {
    try {
      val result = body()
      fail("Expected RATE_LIMITED, got $result")
    } catch (e: VeraHubException) {
      assertEquals(VeraHubException.Kind.RATE_LIMITED, e.kind)
      return e
    }
  }
}
