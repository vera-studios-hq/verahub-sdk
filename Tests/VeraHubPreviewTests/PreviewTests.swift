import Foundation
import Testing
import VeraHub
import VeraHubPreview

@Suite struct PreviewTests {
  @Test func thePreviewTypesCanBeNamedThroughTheirModule() {
    // No type is named like its module, so module-qualified names resolve: with a class named
    // `VeraHubPreview`, `VeraHubPreview.X` would look up `X` in the class instead.
    let server: VeraHubPreview.VeraHubPreviewServer = VeraHubPreview.VeraHubPreviewServer(
      benefitKinds: [.coupon], latency: 0)
    let behaviour: VeraHubPreview.VeraHubPreviewServer.RevealBehaviour = .succeed
    #expect(behaviour == .succeed)
    #expect(server.client.userId == "preview-user")
  }

  @Test func showsTheSampleOffersAndCategoriesWithoutABackend() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    let offers = try await client.offers().loadNext()
    #expect(offers.map(\.brand.name) == ["Alpenwerk"])
    #expect(try await client.offers(category: "pets").loadNext().isEmpty)
    #expect(try await client.offers(category: "fashion").loadNext().count == 1)
    #expect(try await client.categories().first?.key == "fashion")
    let detail = try await client.offerDetail(for: offers[0])
    #expect(detail.offer.coupons.count == 2)
    #expect(detail.couponCodes.count == 1)
  }

  @Test func theSampleListsArePagedByTheChosenPageSize() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    let offer = try #require(try await client.offers(pageSize: 1).loadNext().first)
    _ = try await client.reveal(offer.coupons[1])

    let couponCodes = client.couponCodes(pageSize: 1)
    let first = try await couponCodes.loadNext()
    #expect(await couponCodes.isComplete == false)
    let second = try await couponCodes.loadNext()

    #expect(first.count == 1)
    #expect(second.count == 1)
    #expect(await couponCodes.isComplete)
    #expect(first[0].coupon.id == offer.coupons[1].id)
    #expect(second[0].coupon.id == offer.coupons[0].id)
    #expect(try await client.couponCodes().loadNext().count == 2)
  }

  @Test func codesAreVisiblyFake() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    let couponCodes = try await client.couponCodes().loadNext()
    #expect(couponCodes.count == 1)
    #expect(couponCodes.allSatisfy { $0.code.hasPrefix("PREVIEW-") })
  }

  @Test func revealGivesANewCodeOnceAndThenTheSameOne() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    let notHeld = offer.coupons[1]

    let first = try await client.reveal(notHeld)
    guard case .revealed(let couponCode, created: true) = first else {
      Issue.record("expected a new code, got \(first)")
      return
    }
    #expect(couponCode.code.hasPrefix("PREVIEW-"))
    #expect(couponCode.coupon.id == notHeld.id)
    #expect(couponCode.coupon.title == "10 % auf alles")
    // A code that is the user's for good: no new one comes, before the reveal or after it.
    #expect(couponCode.coupon.nextRevealAt == nil)
    #expect(try await client.offerDetail(for: offer).offer.coupons[1].nextRevealAt == nil)
    #expect(try await client.reveal(notHeld) == .revealed(couponCode, created: false))
    #expect(try await client.couponCodes().loadNext().first == couponCode)
    #expect(try await client.couponCode(couponCodeId: couponCode.id) == couponCode)
    #expect(try await client.offerDetail(for: offer).couponCodes.count == 2)
  }

  @Test func aHeldCouponWithAWaitingPeriodAnswersTheHeldCode() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    let held = try #require(try await client.couponCodes().loadNext().first)
    // The sample: the first coupon is held, and a new code comes when its waiting period ends.
    #expect(held.coupon.id == offer.coupons[0].id)
    let nextRevealAt = try #require(offer.coupons[0].nextRevealAt)
    #expect(nextRevealAt > Date())
    #expect(held.coupon.nextRevealAt == nextRevealAt)

    let result = try await client.reveal(offer.coupons[0])
    #expect(result == .revealed(held, created: false))
    #expect(try await client.couponCodes().loadNext().count == 1)
  }

  @Test func anUnknownCouponOrCouponCodeIsNotFound() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    do {
      _ = try await client.reveal(couponId: "nope")
      Issue.record("Expected couponNotFound")
    } catch let error as VeraHubError {
      #expect(error.kind == .couponNotFound)
    }
    do {
      _ = try await client.couponCode(couponCodeId: "nope")
      Issue.record("Expected couponCodeNotFound")
    } catch let error as VeraHubError {
      #expect(error.kind == .couponCodeNotFound)
    }
  }

  @Test func aPreviewWithoutBenefitKindsFailsAsTheClientDoes() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [], latency: 0).client
    do {
      _ = try await client.categories()
      Issue.record("Expected misconfigured")
    } catch let error as VeraHubError {
      #expect(error.kind == .misconfigured)
    }
  }

  @Test func revealCanAnswerUnavailableAndStillGivesAHeldCode() async throws {
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], reveal: .unavailable(.soldOut), latency: 0
    )
    .client
    let offer = try #require(try await client.offers().loadNext().first)
    #expect(try await client.reveal(offer.coupons[1]) == .unavailable(.soldOut))
    // As on a deployment, the user who holds a code of a sold-out coupon gets that code.
    let held = try #require(try await client.couponCodes().loadNext().first)
    #expect(try await client.reveal(offer.coupons[0]) == .revealed(held, created: false))
  }

  @Test func revealCanAnswerAReasonTheSdkDoesNotKnow() async throws {
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], reveal: .unavailable(.other), latency: 0
    )
    .client
    let offer = try #require(try await client.offers().loadNext().first)
    #expect(try await client.reveal(offer.coupons[1]) == .unavailable(.other))
  }

  @Test func theSampleCouponsAndCodesStayCurrentWhenThePreviewRunsLater() async throws {
    // A preview that starts in 2028, after the sample's own dates.
    let clock = RunawayClock(
      offset: Date(timeIntervalSince1970: 1_831_629_600).timeIntervalSinceNow)
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], userId: "preview-user",
      consent: Consent(analytics: false, personalisation: false), reveal: .succeed, latency: 0,
      clock: clock
    ).client
    let now = clock.now()
    let offer = try #require(try await client.offers().loadNext().first)
    #expect(offer.coupons.compactMap(\.endsAt).allSatisfy { $0 > now })
    let held = try #require(try await client.couponCodes().loadNext().first)
    #expect(try #require(held.expiresAt) > now)
    #expect(try #require(held.coupon.endsAt) > now)
    #expect(!held.isExpired)
    let revealed = try #require(try await client.reveal(offer.coupons[1]).couponCode)
    #expect(try #require(revealed.expiresAt) > now)
  }

  @Test func revealCanBeRateLimited() async throws {
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], reveal: .rateLimited(retryAfter: 42), latency: 0
    ).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.coupons[1])
      Issue.record("Expected rateLimited, got \(result)")
    } catch let error as VeraHubError {
      #expect(error.kind == .rateLimited)
      #expect(error.status == 429)
      #expect(error.problemCode == "rate-limited")
      #expect(error.retryAfter == 42)
    }
    #expect(try await client.couponCodes().loadNext().count == 1)
  }

  @Test func aShortRateLimitIsWaitedOutBeforeTheRevealThrows() async throws {
    let clock = RunawayClock()
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], userId: "preview-user",
      consent: Consent(analytics: true, personalisation: true),
      reveal: .rateLimited(retryAfter: 2.5), latency: 0, clock: clock
    ).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.coupons[1])
      Issue.record("Expected rateLimited, got \(result)")
    } catch let error as VeraHubError {
      #expect(error.kind == .rateLimited)
      #expect(error.retryAfter == 3)
    }
    #expect(clock.waits.filter { $0 == 3 }.count == 2)
  }

  @Test(arguments: [
    (Double.nan, 1.0), (-.infinity, 1), (-5, 1), (0, 1), (.infinity, 86_400), (1e300, 86_400),
  ])
  func anOutOfRangeRetryAfterIsKeptInTheAPIsRange(retryAfter: Double, expected: Double)
    async throws
  {
    let client = VeraHubPreviewServer(
      benefitKinds: [.coupon], userId: "preview-user",
      consent: Consent(analytics: true, personalisation: true),
      reveal: .rateLimited(retryAfter: retryAfter), latency: 0, clock: RunawayClock()
    ).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.coupons[1])
      Issue.record("Expected rateLimited, got \(result)")
    } catch let error as VeraHubError {
      #expect(error.kind == .rateLimited)
      #expect(error.retryAfter == expected)
    }
  }

  @Test func anUnknownOfferIsNotFound() async throws {
    let client = VeraHubPreviewServer(benefitKinds: [.coupon], latency: 0).client
    do {
      _ = try await client.offerDetail(offerId: "nope")
      Issue.record("Expected offerNotFound")
    } catch let error as VeraHubError {
      #expect(error.kind == .offerNotFound)
    }
  }

  @Test func recordsTheViewsTheClientSends() async throws {
    let preview = VeraHubPreviewServer(
      benefitKinds: [.coupon], userId: "preview-user",
      consent: Consent(analytics: true, personalisation: false),
      reveal: .succeed, latency: 0, clock: RunawayClock())
    let offer = try #require(try await preview.client.offers().loadNext().first)
    preview.client.offerBecameVisible(offer)
    for _ in 0..<500 where preview.sentViews.isEmpty {
      try await Task.sleep(nanoseconds: 10_000_000)
    }
    #expect(preview.sentViews.map(\.offerId) == [offer.id])
  }
}

/// A clock whose waits take no real time: each one moves its time on by the wait.
private final class RunawayClock: SDKClock, @unchecked Sendable {
  private let lock = NSLock()
  private var offset: Double

  init(offset: Double = 0) { self.offset = offset }
  private var recorded: [Double] = []

  var waits: [Double] {
    lock.lock()
    defer { lock.unlock() }
    return recorded
  }

  func now() -> Date {
    lock.lock()
    defer { lock.unlock() }
    return Date(timeIntervalSinceNow: offset)
  }

  private func advance(by seconds: Double) {
    lock.lock()
    defer { lock.unlock() }
    offset += seconds
    recorded.append(seconds)
  }

  func sleep(seconds: Double) async throws {
    try Task.checkCancellation()
    advance(by: max(0, seconds))
    try await Task.sleep(nanoseconds: 1_000_000)
  }
}
