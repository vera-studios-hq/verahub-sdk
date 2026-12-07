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
class TestClock(private val scope: TestScope) : SdkClock {
  private val start = Instant.now()
  val waits = mutableListOf<Double>()

  override fun now(): Instant = start.plusMillis(scope.testScheduler.currentTime)

  override suspend fun sleep(seconds: Double) {
    waits += seconds
    delay((seconds * 1000).toLong())
  }
}

class PreviewTest {
  private fun TestScope.preview(
    reveal: VeraHubPreview.RevealBehaviour = VeraHubPreview.RevealBehaviour.Succeed,
    clock: TestClock = TestClock(this),
  ): VeraHubPreview =
    VeraHubPreview(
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
    reveal: VeraHubPreview.RevealBehaviour = VeraHubPreview.RevealBehaviour.Succeed,
    body: suspend TestScope.(VeraHubPreview, TestClock) -> Unit,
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
  fun revealCanAnswerUnavailable() =
    previewTest(VeraHubPreview.RevealBehaviour.Unavailable(RevealUnavailableReason.SoldOut)) {
      preview,
      _ ->
      val offer = preview.client.offers().loadNext().first()
      assertEquals(
        RevealResult.Unavailable(RevealUnavailableReason.SoldOut),
        preview.client.reveal(offer.coupons[0]),
      )
    }

  @Test
  fun revealCanBeRateLimited() =
    previewTest(VeraHubPreview.RevealBehaviour.RateLimited(42.seconds)) { preview, _ ->
      val offer = preview.client.offers().loadNext().first()
      val error = rateLimited { preview.client.reveal(offer.coupons[1]) }
      assertEquals(429, error.status)
      assertEquals("rate-limited", error.problemCode)
      assertEquals(42.seconds, error.retryAfter)
      assertEquals(1, preview.client.couponCodes().loadNext().size)
    }

  @Test
  fun aShortRateLimitIsWaitedOutBeforeTheRevealThrows() =
    previewTest(VeraHubPreview.RevealBehaviour.RateLimited(2500.milliseconds)) { preview, clock ->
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
      val preview = preview(VeraHubPreview.RevealBehaviour.RateLimited(retryAfter))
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
    val preview = VeraHubPreview(setOf(BenefitKind.COUPON))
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
