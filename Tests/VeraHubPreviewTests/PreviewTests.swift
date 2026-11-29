import Foundation
import Testing
import VeraHub
import VeraHubPreview

@Suite struct PreviewTests {
  @Test func showsTheSampleOffersAndCategoriesWithoutABackend() async throws {
    let client = VeraHubPreview(latency: 0).client
    let offers = try await client.offers().loadNext()
    #expect(offers.map(\.brand.name) == ["Alpenwerk"])
    #expect(try await client.offers(category: "pets").loadNext().isEmpty)
    #expect(try await client.offers(category: "fashion").loadNext().count == 1)
    #expect(try await client.categories().first?.key == "fashion")
    let detail = try await client.offerDetail(for: offers[0])
    #expect(detail.benefits.count == 2)
  }

  @Test func theSampleListsArePagedByTheChosenPageSize() async throws {
    let client = VeraHubPreview(latency: 0).client
    let offer = try #require(try await client.offers(pageSize: 1).loadNext().first)
    _ = try await client.reveal(offer.benefits[1])

    let holdings = client.holdings(pageSize: 1)
    let first = try await holdings.loadNext()
    #expect(await holdings.isComplete == false)
    let second = try await holdings.loadNext()

    #expect(first.count == 1)
    #expect(second.count == 1)
    #expect(await holdings.isComplete)
    #expect(first[0].holding.benefitId == offer.benefits[1].id)
    #expect(second[0].holding.benefitId == offer.benefits[0].id)
    #expect(try await client.holdings().loadNext().count == 2)
  }

  @Test func codesAreVisiblyFake() async throws {
    let client = VeraHubPreview(latency: 0).client
    let holdings = try await client.holdings().loadNext()
    #expect(holdings.count == 1)
    #expect(holdings.allSatisfy { $0.holding.coupon?.code.hasPrefix("PREVIEW-") == true })
  }

  @Test func revealGivesANewCodeOnceAndThenTheSameHolding() async throws {
    let client = VeraHubPreview(latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    let notHeld = offer.benefits[1]

    let first = try await client.reveal(notHeld)
    guard case .revealed(let holding, _) = first else {
      Issue.record("expected revealed, got \(first)")
      return
    }
    #expect(holding.coupon?.code.hasPrefix("PREVIEW-") == true)
    #expect(holding.benefitId == notHeld.id)
    // A code that is the user's for good: no new one comes, before the reveal or after it.
    #expect(first == .revealed(holding, nextRevealAt: nil))
    #expect(try await client.offerDetail(for: offer).benefits[1].nextRevealAt == nil)
    #expect(try await client.reveal(notHeld) == .alreadyHeld(holding, nextRevealAt: nil))
    let held = try await client.holdings().loadNext()
    #expect(held.first?.holding == holding)
    #expect(held.first?.benefit.title == "10 % auf alles")
    #expect(try await client.offerDetail(for: offer).holdings.count == 2)
  }

  @Test func aHeldBenefitWithACooldownAnswersCooldownWithTheHeldCode() async throws {
    let client = VeraHubPreview(latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    let held = try #require(try await client.holdings().loadNext().first?.holding)
    // The sample: the first benefit is held, and a new code comes when its cooldown ends.
    #expect(held.benefitId == offer.benefits[0].id)
    let state = try await client.offerDetail(for: offer).benefits[0]
    let nextRevealAt = try #require(state.nextRevealAt)
    #expect(nextRevealAt > Date())

    let result = try await client.reveal(offer.benefits[0])
    #expect(result == .cooldown(held, nextRevealAt: nextRevealAt))
    #expect(try await client.holdings().loadNext().count == 1)
  }

  @Test func revealCanAnswerUnavailable() async throws {
    let client = VeraHubPreview(reveal: .unavailable(.soldOut), latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    #expect(try await client.reveal(offer.benefits[0]) == .unavailable(.soldOut))
  }

  @Test func revealCanBeRateLimited() async throws {
    let client = VeraHubPreview(reveal: .rateLimited(retryAfter: 42), latency: 0).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.benefits[1])
      Issue.record("Expected rateLimited, got \(result)")
    } catch let error as VeraHubError {
      #expect(error.kind == .rateLimited)
      #expect(error.status == 429)
      #expect(error.problemCode == "rate-limited")
      #expect(error.retryAfter == 42)
    }
    #expect(try await client.holdings().loadNext().count == 1)
  }

  @Test func aShortRateLimitIsWaitedOutBeforeTheRevealThrows() async throws {
    let clock = RunawayClock()
    let client = VeraHubPreview(
      userId: "preview-user", consent: Consent(analytics: true, personalisation: true),
      reveal: .rateLimited(retryAfter: 2.5), latency: 0, clock: clock
    ).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.benefits[1])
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
    let client = VeraHubPreview(
      userId: "preview-user", consent: Consent(analytics: true, personalisation: true),
      reveal: .rateLimited(retryAfter: retryAfter), latency: 0, clock: RunawayClock()
    ).client
    let offer = try #require(try await client.offers().loadNext().first)
    do {
      let result = try await client.reveal(offer.benefits[1])
      Issue.record("Expected rateLimited, got \(result)")
    } catch let error as VeraHubError {
      #expect(error.kind == .rateLimited)
      #expect(error.retryAfter == expected)
    }
  }

  @Test func anUnknownOfferIsNotFound() async throws {
    let client = VeraHubPreview(latency: 0).client
    do {
      _ = try await client.offerDetail(offerId: "nope")
      Issue.record("Expected offerNotFound")
    } catch let error as VeraHubError {
      #expect(error.kind == .offerNotFound)
    }
  }

  @Test func recordsTheViewsTheClientSends() async throws {
    let preview = VeraHubPreview(
      userId: "preview-user", consent: Consent(analytics: true, personalisation: false),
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
  private var offset = 0.0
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
