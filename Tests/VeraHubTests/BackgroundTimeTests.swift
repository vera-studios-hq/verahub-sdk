import Foundation
import Testing

@testable import VeraHub

/// The system's background time, as a test sees it: each claim, whether it was given back, and
/// a way to let the time run out.
final class FakeBackgroundTime: BackgroundTime, @unchecked Sendable {
  private let lock = NSLock()
  private var expiryHandlers: [@Sendable () -> Void] = []
  private var _releases = 0
  /// The system cannot grant time: each claim expires while it is asked for.
  var expiresAtOnce = false

  /// Claims of background time so far.
  var claims: Int { lock.locked { expiryHandlers.count } }
  /// Calls that gave a claim back.
  var releases: Int { lock.locked { _releases } }

  func begin(expired: @escaping @Sendable () -> Void) -> @Sendable () -> Void {
    lock.locked { expiryHandlers.append(expired) }
    if expiresAtOnce { expired() }
    return { [self] in lock.locked { _releases += 1 } }
  }

  /// Lets the time of the latest claim run out, as the system does.
  func expire() {
    let handler = lock.locked { expiryHandlers.last }
    handler?()
  }
}

/// A switch a fake API handler waits on, to hold a request open.
final class Latch: @unchecked Sendable {
  private let lock = NSLock()
  private var open = false

  func release() { lock.locked { open = true } }

  /// Waits until released, or throws when the request is cancelled.
  func wait() async throws {
    while !lock.locked({ open }) {
      try await Task.sleep(nanoseconds: 5_000_000)
    }
  }
}

@Suite struct BackgroundTimeTests {
  /// A client with one view queued and not sent yet.
  private func viewQueued(_ harness: ViewHarness) async throws {
    let offer = try await harness.feed()[0]
    await eventually("the consent") { !harness.api.received("PUT", "/v1/me/consent").isEmpty }
    harness.client.offerBecameVisible(offer)
    await harness.timersWaiting(2)
    await harness.pass(1.5)
    #expect(harness.sentViews.isEmpty)
  }

  @Test func goingToTheBackgroundSendsTheViewsInBackgroundTimeAndGivesItBackAfterwards()
    async throws
  {
    let api = FakeAPI()
    let held = Latch()
    api.on("POST", "/v1/me/events") { _ in
      try await held.wait()
      return .noContent
    }
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)

    harness.client.wentToBackground()
    await eventually("the send") { !api.received("POST", "/v1/me/events").isEmpty }

    #expect(time.claims == 1)
    #expect(time.releases == 0)
    held.release()
    await eventually("the time given back") { time.releases == 1 }
    #expect(harness.sentViews.map { $0["offerId"] } == ["o-1"])
    await settle()
    #expect(time.claims == 1)
    #expect(time.releases == 1)
  }

  @Test func whenTheTimeRunsOutTheSendIsCutOffAndItsViewsStayQueued() async throws {
    let api = FakeAPI()
    let held = Latch()
    let cutOff = Locked(0)
    api.on("POST", "/v1/me/events") { _ in
      do {
        try await held.wait()
      } catch {
        cutOff.withLock { $0 += 1 }
        throw error
      }
      return .noContent
    }
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)

    harness.client.wentToBackground()
    await eventually("the send") { !api.received("POST", "/v1/me/events").isEmpty }
    time.expire()

    await eventually("the send cut off") { cutOff.withLock { $0 } == 1 }
    await settle()
    #expect(time.releases == 1)
    // The app is back: the next periodic send carries the view.
    held.release()
    await harness.pass(6)
    await eventually("the view sent again") {
      api.received("POST", "/v1/me/events").count == 2
    }
    #expect(harness.sentViews.map { $0["offerId"] } == ["o-1", "o-1"])
    #expect(time.claims == 1)
    #expect(time.releases == 1)
  }

  @Test func timeThatRunsOutWhileItIsAskedForStartsNoSend() async throws {
    let time = FakeBackgroundTime()
    time.expiresAtOnce = true
    let harness = ViewHarness(backgroundTime: time)
    try await viewQueued(harness)

    harness.client.wentToBackground()
    await eventually("the time given back") { time.releases == 1 }
    await settle()

    #expect(time.claims == 1)
    #expect(time.releases == 1)
    #expect(harness.api.received("POST", "/v1/me/events").isEmpty)
  }

  @Test func noTimeIsAskedForWithoutViewsToSend() async throws {
    let time = FakeBackgroundTime()
    let harness = ViewHarness(backgroundTime: time)
    _ = try await harness.feed()
    await eventually("the consent") { !harness.api.received("PUT", "/v1/me/consent").isEmpty }

    harness.client.wentToBackground()
    await settle()

    #expect(time.claims == 0)
  }

  @Test func noTimeIsAskedForWithoutAnalyticsConsent() async throws {
    let time = FakeBackgroundTime()
    let harness = ViewHarness(backgroundTime: time)
    try await viewQueued(harness)
    harness.client.updateConsent(Consent(analytics: false, personalisation: false))

    harness.client.wentToBackground()
    await settle()

    #expect(time.claims == 0)
  }

  @Test func noTimeIsAskedForAfterSigningOut() async throws {
    let time = FakeBackgroundTime()
    let harness = ViewHarness(backgroundTime: time)
    try await viewQueued(harness)
    harness.client.signOut()

    harness.client.wentToBackground()
    await settle()

    #expect(time.claims == 0)
  }
}
