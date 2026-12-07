import Foundation

/// Turns the app's visibility reports into offer views: an offer visible for one second is one
/// view, once per feed load and offer, and only with analytics consent.
final class ViewTracker: Sendable {
  struct Key: Hashable {
    let feedId: String
    let offerId: String
  }

  private struct State {
    var analytics: Bool
    var ended = false
    var visible: [Key: (id: UUID, feed: FeedLoad, timer: Task<Void, Never>)] = [:]
    var viewed: Set<Key> = []
  }

  /// How long an offer must stay visible to count as viewed.
  static let viewDuration = 1.0
  /// How long after a feed load its views are counted. The API takes views up to 24 hours after
  /// the load, counted from its own clock; the margin covers that and time in the queue.
  static let feedLifetime = 23 * 3600.0

  private let state: Locked<State>
  private let clock: any SDKClock
  private let log: Log
  private let viewed: @Sendable (WireClientEvent, FeedLoad) -> Void

  init(
    analytics: Bool, clock: any SDKClock, log: Log,
    viewed: @escaping @Sendable (WireClientEvent, FeedLoad) -> Void
  ) {
    state = Locked(State(analytics: analytics))
    self.clock = clock
    self.log = log
    self.viewed = viewed
  }

  func becameVisible(_ offer: Offer) {
    guard let feed = offer.feed, feed.loadedAt != nil else {
      log.debug("Offer \(offer.id) was not listed by this client; its visibility is not counted.")
      return
    }
    guard !feed.isExpired(at: clock.now()) else {
      log.debug("Offer \(offer.id) is from a feed load over a day old; load the list again.")
      return
    }
    let key = Key(feedId: feed.id, offerId: offer.id)
    state.withLock { state in
      guard state.analytics, !state.ended, !state.viewed.contains(key), state.visible[key] == nil
      else { return }
      let id = UUID()
      let timer = Task { [weak self, clock] in
        guard (try? await clock.sleep(seconds: Self.viewDuration)) != nil else { return }
        self?.elapsed(key, id: id)
      }
      state.visible[key] = (id, feed, timer)
    }
  }

  func becameHidden(_ offer: Offer) {
    guard let feedId = offer.feedId else { return }
    let key = Key(feedId: feedId, offerId: offer.id)
    state.withLock { $0.visible.removeValue(forKey: key)?.timer.cancel() }
  }

  /// Without analytics consent, running timers stop and new reports are ignored.
  func setAnalytics(_ analytics: Bool) {
    state.withLock { state in
      state.analytics = analytics
      if !analytics { Self.stopAll(&state) }
    }
  }

  func end() {
    state.withLock { state in
      state.ended = true
      Self.stopAll(&state)
    }
  }

  private static func stopAll(_ state: inout State) {
    for (_, entry) in state.visible { entry.timer.cancel() }
    state.visible.removeAll()
  }

  private func elapsed(_ key: Key, id: UUID) {
    let feed: FeedLoad? = state.withLock { state in
      guard let entry = state.visible[key], entry.id == id, state.analytics, !state.ended else {
        return nil
      }
      state.visible.removeValue(forKey: key)
      return state.viewed.insert(key).inserted ? entry.feed : nil
    }
    guard let feed else { return }
    log.debug("Offer \(key.offerId) was viewed in feed \(key.feedId).")
    viewed(
      WireClientEvent(
        id: UUID().uuidString.lowercased(), name: "offerViewed", occurredAt: clock.now(),
        properties: ["offerId": key.offerId, "feedId": key.feedId]), feed)
  }
}

/// Sends the consent and the queued events. Consent is sent when the client starts and on each
/// change; events leave the device only with analytics consent, and only after the consent was
/// sent. The queue is in memory: it is sent every few seconds, when it is full, and when the app
/// goes to the background, and a batch that failed a few times is dropped.
///
/// A send VeraHub or the connection cannot take now, or that the token callback or VeraHub's
/// refusal of the token stopped, pauses every send for a growing time. A send VeraHub refuses
/// for good, such as an invalid request, stops the client's own sends, and drops the queue,
/// until the consent changes.
actor EventPipeline {
  /// Seconds between sends.
  static let interval = 5.0
  /// Queued events that trigger a send at once.
  static let batchSize = 20
  /// The API takes at most this many events per request.
  static let requestLimit = 100
  /// The most events held; the oldest go first.
  static let capacity = 500
  /// Failed sends after which an event is dropped.
  static let attempts = 3
  /// The pause after a first failed send, in seconds; each next one doubles it.
  static let firstPause = 5.0
  /// The longest pause, in seconds.
  static let longestPause = 300.0

  private struct Queued {
    let event: WireClientEvent
    let feed: FeedLoad
    /// The consent's withdrawal count when the view was queued; a later withdrawal drops it.
    let withdrawals: Int
    var failures = 0
  }

  /// The newest consent, its number, and how often analytics consent was withdrawn.
  private struct ConsentState: Sendable {
    var value: Consent
    var version = 0
    var withdrawals = 0
  }

  private enum Outcome {
    /// Not a failure: the send no longer applied, or the client ended.
    case ignore
    /// A pause, at least `retryAfter` seconds.
    case pause(retryAfter: Double?)
    case stop
  }

  private let session: Session
  /// The newest consent and its number, set without waiting, so changes keep their order.
  private let consent: Locked<ConsentState>
  private var sentVersion: Int?
  private var queue: [Queued] = []
  /// The send under way; every flush waits for it.
  private var sending: Task<Void, Never>?
  private var flushAgain = false
  private var ended = false
  private var loop: Task<Void, Never>?
  private var failedSends = 0
  private var pausedUntil: Date?
  private var stopped = false
  /// The consent number the pause or stop belongs to; a newer consent lifts both.
  private var pausedVersion = 0

  init(session: Session, consent: Consent) {
    self.session = session
    self.consent = Locked(ConsentState(value: consent))
  }

  /// Sends the consent now and then the queue every few seconds, until the client ends.
  func start() {
    guard loop == nil, !ended else { return }
    loop = Task { [weak self, clock = session.clock] in
      await self?.flush()
      while !Task.isCancelled {
        guard (try? await clock.sleep(seconds: Self.interval)) != nil, let pipeline = self else {
          return
        }
        await pipeline.flush()
      }
    }
  }

  /// Records a change of consent at once and sends it soon; an unchanged consent is not sent.
  nonisolated func setConsent(_ consent: Consent) {
    let changed = self.consent.withLock { current in
      guard current.value != consent else { return false }
      // Views queued before a withdrawal never leave, also when consent is given again.
      if current.value.analytics && !consent.analytics { current.withdrawals += 1 }
      current.value = consent
      current.version += 1
      return true
    }
    if changed { Task { await flush() } }
  }

  func enqueue(_ event: WireClientEvent, feed: FeedLoad) {
    let current = consent.withLock { $0 }
    guard current.value.analytics, !ended, !stopped else { return }
    queue.append(Queued(event: event, feed: feed, withdrawals: current.withdrawals))
    if queue.count > Self.capacity {
      session.log.error("The event queue is full; dropping the oldest offer view.")
      queue.removeFirst(queue.count - Self.capacity)
    }
    if queue.count >= Self.batchSize { Task { await flush() } }
  }

  func end() {
    ended = true
    queue.removeAll()
    loop?.cancel()
    loop = nil
  }

  /// Whether a send now would carry offer views.
  func hasViewsToSend() -> Bool {
    !ended && !stopped && consent.withLock { $0.value.analytics } && !queue.isEmpty
  }

  /// Sends the consent if it has not been sent, then the queue in batches; does nothing while
  /// sends are paused or stopped. A send under way is not started twice: the call waits for it,
  /// and it sends once more for what was queued meanwhile. Cancelling a call cancels the send
  /// under way for every call waiting on it, and drops that once more; what it did not send stays
  /// queued, and the periodic send takes it and any newer consent up.
  func flush() async {
    guard !ended, !Task.isCancelled else { return }
    let send: Task<Void, Never>
    if let sending {
      flushAgain = true
      send = sending
    } else {
      send = Task { await self.sendUntilDone() }
      sending = send
    }
    await withTaskCancellationHandler {
      await send.value
    } onCancel: {
      send.cancel()
    }
  }

  private func sendUntilDone() async {
    defer { sending = nil }
    repeat {
      flushAgain = false
      guard mayFlush() else { return }
      await flushOnce()
    } while flushAgain && !ended && !Task.isCancelled
  }

  private func mayFlush() -> Bool {
    let version = consent.withLock { $0.version }
    if version != pausedVersion {
      pausedVersion = version
      failedSends = 0
      pausedUntil = nil
      stopped = false
    }
    if stopped { return false }
    if let pausedUntil, session.clock.now() < pausedUntil { return false }
    return true
  }

  private func flushOnce() async {
    let state = consent.withLock { $0 }
    let (current, version) = (state.value, state.version)
    if !current.analytics { queue.removeAll() }
    if sentVersion != version {
      do {
        let body = WireConsent(
          analytics: current.analytics, personalisation: current.personalisation)
        // A newer consent replaces this one, and is sent next.
        _ = try await session.dataOrProblem(
          .send("PUT", "consent") { body }
            .only { [consent] in consent.withLock { $0.version } == version })
        sentVersion = version
        succeeded()
      } catch {
        switch Self.outcome(of: error) {
        case .ignore:
          break
        case .pause(let retryAfter):
          session.log.error("Sending the consent failed; it is sent again later: \(error)")
          pause(retryAfter: retryAfter)
        case .stop:
          session.log.error(
            "VeraHub refused the consent; it is sent again when it changes: \(error)"
          )
          stop()
        }
        return
      }
    }

    while sentVersion == consent.withLock({ $0.version }), consent.withLock({ $0.value.analytics }),
      !ended, !queue.isEmpty
    {
      // Views from before a withdrawal, or of a feed load the API no longer takes, never leave.
      let withdrawals = consent.withLock { $0.withdrawals }
      let now = session.clock.now()
      queue.removeAll { $0.withdrawals != withdrawals || $0.feed.isExpired(at: now) }
      guard !queue.isEmpty else { return }
      let batch = queue.prefix(Self.requestLimit).map(\.event)
      let ids = Set(batch.map(\.id))
      do {
        // `sentAt` is stamped at each attempt, so the server can correct the device's clock.
        _ = try await session.dataOrProblem(
          .send("POST", "events") { [clock = session.clock] in
            WireSendEvents(sentAt: clock.now(), events: batch)
          }
          .only { [consent] in
            consent.withLock { $0.value.analytics && $0.withdrawals == withdrawals }
          })
        queue.removeAll { ids.contains($0.event.id) }
        succeeded()
      } catch {
        switch Self.outcome(of: error) {
        case .ignore:
          let current = consent.withLock { $0 }
          if !current.value.analytics { queue.removeAll() }
          queue.removeAll { $0.withdrawals != current.withdrawals }
          return
        case .pause(let retryAfter):
          let before = queue.count
          queue = queue.compactMap { queued in
            guard ids.contains(queued.event.id) else { return queued }
            var queued = queued
            queued.failures += 1
            return queued.failures < Self.attempts ? queued : nil
          }
          let dropped = before - queue.count
          session.log.error(
            "Sending \(batch.count) offer views failed\(dropped > 0 ? "; dropped \(dropped)" : ""): \(error)"
          )
          pause(retryAfter: retryAfter)
        case .stop:
          session.log.error(
            "VeraHub refused \(batch.count) offer views; no more are sent: \(error)")
          stop()
        }
        return
      }
    }
  }

  private func succeeded() {
    failedSends = 0
    pausedUntil = nil
  }

  private func pause(retryAfter: Double?) {
    failedSends += 1
    let growing = min(Self.firstPause * pow(2, Double(failedSends - 1)), Self.longestPause)
    pausedUntil = session.clock.now().addingTimeInterval(max(growing, retryAfter ?? 0))
  }

  private func stop() {
    stopped = true
    queue.removeAll()
  }

  /// What a failed send means for the next ones.
  private static func outcome(of error: any Error) -> Outcome {
    if error is CancellationError || error is Abandoned { return .ignore }
    if let problem = error as? Problem {
      let refusedToken = ["user-mismatch", "user-token-invalid", "user-token-expired"]
      if problem.status == 429 || problem.status >= 500
        || refusedToken.contains(problem.code ?? "")
      {
        return .pause(retryAfter: problem.retryAfter)
      }
      return .stop
    }
    if let error = error as? VeraHubError {
      if error.kind == .signedOut { return .ignore }
      if error.badToken || error.kind == .noConnection
        || (error.kind == .unexpected && error.status == nil)
      {
        return .pause(retryAfter: nil)
      }
      return .stop
    }
    // The token callback's own error.
    return .pause(retryAfter: nil)
  }
}
