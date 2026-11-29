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

  @Test func withoutViewsAPausedConsentIsStillSentAtTheTransitionAndNoTimeIsAskedFor()
    async throws
  {
    let api = FakeAPI()
    let consentFails = Locked(true)
    api.on("PUT", "/v1/me/consent") { _ in
      consentFails.withLock { $0 }
        ? .problem("rate-limited", headers: ["Retry-After": "12"])
        : .ok("responses/replaceConsent.200")
    }
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    await eventually("the first consent") { api.received("PUT", "/v1/me/consent").count == 1 }
    // The pause is over, and the next periodic send is not due yet.
    await harness.pass(13)
    #expect(api.received("PUT", "/v1/me/consent").count == 1)
    consentFails.withLock { $0 = false }

    harness.client.wentToBackground()

    await eventually("the consent sent") { api.received("PUT", "/v1/me/consent").count == 2 }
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

  /// Holds the events requests open, and counts those cut off.
  private func heldEvents(_ api: FakeAPI) -> (Latch, Locked<Int>) {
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
    return (held, cutOff)
  }

  @Test func aSendThePeriodicSendStartedIsCoveredUntilItIsOver() async throws {
    let api = FakeAPI()
    let (held, _) = heldEvents(api)
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)
    await harness.pass(untilReceived: 1, "POST", "/v1/me/events")

    harness.client.wentToBackground()
    await eventually("the claim") { time.claims == 1 }
    await settle()

    #expect(time.releases == 0)
    held.release()
    await eventually("the time given back") { time.releases == 1 }
    #expect(api.received("POST", "/v1/me/events").count == 1)
  }

  @Test func timeRunningOutCutsOffASendThePeriodicSendStarted() async throws {
    let api = FakeAPI()
    let (held, cutOff) = heldEvents(api)
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)
    await harness.pass(untilReceived: 1, "POST", "/v1/me/events")
    harness.client.wentToBackground()
    await eventually("the claim") { time.claims == 1 }

    time.expire()

    await eventually("the send cut off") { cutOff.withLock { $0 } == 1 }
    #expect(time.releases == 1)
    held.release()
    await harness.pass(6)
    await eventually("the view sent again") {
      api.received("POST", "/v1/me/events").count == 2
    }
    #expect(harness.sentViews.map { $0["offerId"] } == ["o-1", "o-1"])
  }

  @Test func aRefusedSendGivesTheTimeBackOnce() async throws {
    let api = FakeAPI()
    api.on("POST", "/v1/me/events", .problem("request-invalid"))
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)

    harness.client.wentToBackground()
    await eventually("the time given back") { time.releases == 1 }
    await settle()

    #expect(api.received("POST", "/v1/me/events").count == 1)
    #expect(time.claims == 1)
    #expect(time.releases == 1)
  }

  @Test func timeRunningOutAfterTheSendWasOverCutsOffNothingLater() async throws {
    let api = FakeAPI()
    let time = FakeBackgroundTime()
    let harness = ViewHarness(api: api, backgroundTime: time)
    try await viewQueued(harness)
    harness.client.wentToBackground()
    await eventually("the time given back") { time.releases == 1 }
    let (held, cutOff) = heldEvents(api)
    let offer = try await harness.feed()[1]
    harness.client.offerBecameVisible(offer)
    await harness.pass(6)
    await eventually("the next send") { api.received("POST", "/v1/me/events").count == 2 }

    time.expire()
    await settle()

    #expect(cutOff.withLock { $0 } == 0)
    #expect(time.releases == 1)
    held.release()
  }
}

/// `SystemBackgroundTime` on a stand-in for `performExpiringActivity`, which runs each block on
/// another thread as the system does and records when it returns.
@Suite struct SystemBackgroundTimeTests {
  final class System: @unchecked Sendable {
    private let lock = NSLock()
    private var blocks: [@Sendable (Bool) -> Void] = []
    private var _returned = 0
    var returned: Int { lock.locked { _returned } }

    var perform: SystemBackgroundTime.Perform {
      { [self] _, block in lock.locked { blocks.append(block) } }
    }

    /// Runs the activity's block, as the system does, on another thread.
    func call(expired: Bool) {
      let block = lock.locked { blocks.last! }
      Thread.detachNewThread { [self] in
        block(expired)
        lock.locked { _returned += 1 }
      }
    }
  }

  @Test func theActivityLastsUntilTheTimeIsGivenBack() async throws {
    let system = System()
    let expired = Locked(0)
    let giveBack = SystemBackgroundTime(perform: system.perform).begin {
      expired.withLock { $0 += 1 }
    }
    system.call(expired: false)
    await settle()
    #expect(system.returned == 0)

    giveBack()

    await eventually("the activity over") { system.returned == 1 }
    #expect(expired.withLock { $0 } == 0)
  }

  @Test func theTimeRunningOutEndsTheActivityAndSaysSoOnce() async throws {
    let system = System()
    let expired = Locked(0)
    let time = SystemBackgroundTime(perform: system.perform)
    let claim = BackgroundClaim(time) { expired.withLock { $0 += 1 } }
    system.call(expired: false)
    await settle()

    system.call(expired: true)

    await eventually("both blocks returned") { system.returned == 2 }
    #expect(expired.withLock { $0 } == 1)
    claim.end()
    #expect(expired.withLock { $0 } == 1)
  }

  @Test func timeTheSystemDoesNotGrantDoesNotHang() async throws {
    let system = System()
    let expired = Locked(0)
    _ = SystemBackgroundTime(perform: system.perform).begin { expired.withLock { $0 += 1 } }

    system.call(expired: true)

    await eventually("the block returned") { system.returned == 1 }
    #expect(expired.withLock { $0 } == 1)
  }

  @Test func aClaimGivenBackHasNothingToCutOffWhenTheTimeRunsOut() {
    let time = FakeBackgroundTime()
    let cutOffs = Locked(0)
    let claim = BackgroundClaim(time) { cutOffs.withLock { $0 += 1 } }
    claim.end()

    time.expire()
    claim.end()

    #expect(cutOffs.withLock { $0 } == 0)
    #expect(time.releases == 1)
  }

  @Test func timeGivenBackBeforeTheSystemRunsTheBlockDoesNotHoldIt() async throws {
    let system = System()
    let giveBack = SystemBackgroundTime(perform: system.perform).begin {}
    giveBack()

    system.call(expired: false)

    await eventually("the block returned") { system.returned == 1 }
  }
}
