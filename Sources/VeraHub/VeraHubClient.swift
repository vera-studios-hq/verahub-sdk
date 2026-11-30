import Foundation

/// The VeraHub client for one end user of your app.
///
/// Create one when a user signs in and keep it while they stay signed in; when they sign out or
/// another user signs in, call ``signOut()`` and create a new client. The client keeps nothing on
/// disk: its token, offer views, and timers live in memory and end with it.
///
/// ```swift
/// let client = VeraHubClient(environment: .sandbox, userId: user.id, consent: consent) { userId in
///   try await myBackend.verahubToken(for: userId)
/// }
/// let offers = client.offers()
/// let firstPage = try await offers.loadNext()
/// ```
public final class VeraHubClient: Sendable {
  /// This SDK's version, as it names itself to VeraHub.
  public static let sdkVersion = "0.1.0"

  /// The end user this client acts for.
  public let userId: String

  private let session: Session
  private let views: ViewTracker
  private let pipeline: EventPipeline
  private let backgroundTime: (any BackgroundTime)?
  private let observer: Locked<Observer?> = Locked(nil)

  /// Creates a client for one end user.
  ///
  /// - Parameters:
  ///   - environment: The deployment your backend's user tokens come from.
  ///   - userId: Your id of the user, as your backend names them when it asks VeraHub for a token:
  ///     1 to 128 letters, digits, `.`, `_`, `~`, or `-`, starting with a letter or digit.
  ///   - consent: The consent the user has given. Pass changes to ``updateConsent(_:)``.
  ///   - logLevel: How much the SDK writes to the system log; off by default.
  ///   - token: Returns a user token for `userId` from your backend. The client calls it when it
  ///     starts, because it then sends the consent; when VeraHub says the token expired; and
  ///     again, after growing pauses for its own background sends, after VeraHub refused a token
  ///     or the callback threw. An error it throws is rethrown by the call that needed the token.
  public convenience init(
    environment: VeraHubEnvironment, userId: String, consent: Consent,
    logLevel: VeraHubLogLevel = .off,
    token: @escaping @Sendable (_ userId: String) async throws -> String
  ) {
    self.init(
      environment: environment, userId: userId, consent: consent, logLevel: logLevel,
      token: token, transport: URLSessionTransport(), clock: SystemClock(),
      context: .current(), backgroundTime: Self.systemBackgroundTime)
  }

  /// A client on another transport and clock, for the preview module and tests.
  package convenience init(
    userId: String, consent: Consent, logLevel: VeraHubLogLevel = .off,
    token: @escaping @Sendable (_ userId: String) async throws -> String,
    transport: any Transport, clock: (any SDKClock)? = nil,
    backgroundTime: (any BackgroundTime)? = nil
  ) {
    self.init(
      environment: .custom(URL(string: "https://publisher-api.invalid")!), userId: userId,
      consent: consent, logLevel: logLevel, token: token, transport: transport,
      clock: clock ?? SystemClock(), context: .current(), backgroundTime: backgroundTime)
  }

  init(
    environment: VeraHubEnvironment, userId: String, consent: Consent, logLevel: VeraHubLogLevel,
    token: @escaping @Sendable (String) async throws -> String, transport: any Transport,
    clock: any SDKClock, context: ClientContext, backgroundTime: (any BackgroundTime)?
  ) {
    let log = Log(level: logLevel)
    self.userId = userId
    session = Session(
      environment: environment, userId: userId, token: token, transport: transport, clock: clock,
      context: context, log: log)
    let pipeline = EventPipeline(session: session, consent: consent)
    self.pipeline = pipeline
    self.backgroundTime = backgroundTime
    views = ViewTracker(analytics: consent.analytics, clock: clock, log: log) { event, feed in
      Task { await pipeline.enqueue(event, feed: feed) }
    }
    Task { await pipeline.start() }
    observeBackground()
  }

  deinit {
    if let observer = observer.withLock({ $0 }) {
      NotificationCenter.default.removeObserver(observer.token)
    }
    session.markEnded()
    views.end()
    Task { [pipeline] in await pipeline.end() }
  }

  // MARK: Offers

  /// The offers listed for the user, newest feed load: each call starts a new one.
  ///
  /// - Parameters:
  ///   - category: Only offers in this category, by its key; `nil` for all.
  ///   - pageSize: Up to this many offers per page, 1 to 100: a smaller size counts as 1, a
  ///     larger one as 100. `nil` for VeraHub's default of 50.
  public func offers(category: String? = nil, pageSize: Int? = nil) -> PagedList<Offer> {
    let feed = Locked<FeedLoad?>(nil)
    return PagedList { [self] cursor in
      var query = Endpoint.benefitKinds + Endpoint.limit(pageSize)
      if let category { query.append(URLQueryItem(name: "category", value: category)) }
      if let cursor { query.append(URLQueryItem(name: "cursor", value: cursor)) }
      let page = try await session.decode(WireOfferList.self, .get("offers", query: query))
      // One feed load keeps the feedId of its first page, and the time it was loaded.
      let load = feed.withLock { feed in
        if feed == nil { feed = FeedLoad(id: page.feedId, loadedAt: session.clock.now()) }
        return feed
      }
      return (
        page.items.readable("the offers", log: session.log).map { $0.model(feed: load) },
        page.nextCursor
      )
    }
  }

  /// Every category, in VeraHub's order, each with the number of offers listed in it.
  public func categories() async throws -> [CategorySummary] {
    try await session.decode(
      WireCategoryList.self, .get("categories", query: Endpoint.benefitKinds)
    ).items.readable("the categories", log: session.log).map(\.model)
  }

  /// The detail of an offer from a list, with what belongs to the user.
  public func offerDetail(for offer: Offer) async throws -> OfferDetail {
    try await loadOfferDetail(offerId: offer.id, feed: offer.feed)
  }

  /// The detail of an offer by its id, for an offer opened from elsewhere, such as a deep link
  /// or a holding.
  public func offerDetail(offerId: String) async throws -> OfferDetail {
    try await loadOfferDetail(offerId: offerId, feed: nil)
  }

  /// The detail of an offer from a list by its id and the list's ``Offer/feedId``, for a detail
  /// screen that gets only plain values, so the open is traced to that list. A `nil` or empty
  /// `feedId` is the same as ``offerDetail(offerId:)``, and so is one longer than VeraHub takes
  /// (64 characters). Views of the detail's offer are not counted; report them on the list's
  /// offers.
  public func offerDetail(offerId: String, feedId: String?) async throws -> OfferDetail {
    // A feedId VeraHub would refuse is left out, so a value the app stored never fails the call.
    let feed = feedId.flatMap { (1...64).contains($0.unicodeScalars.count) ? $0 : nil }
    return try await loadOfferDetail(
      offerId: offerId, feed: feed.map { FeedLoad(id: $0, loadedAt: nil) })
  }

  private func loadOfferDetail(offerId: String, feed: FeedLoad?) async throws -> OfferDetail {
    var query = Endpoint.benefitKinds
    // The feed load it was opened from, so the open traces back to its list; VeraHub ignores
    // one that is too old.
    if let feed { query.append(URLQueryItem(name: "feedId", value: feed.id)) }
    return try await session.decode(
      WireOfferDetail.self, .get("offers", try Session.pathId(offerId), query: query)
    ).model(feed: feed)
  }

  // MARK: Coupons

  /// Reveals a coupon to the user: gives them a code, or tells why they cannot get one now.
  public func reveal(_ benefit: Benefit) async throws -> RevealResult {
    try await reveal(benefitId: benefit.id)
  }

  /// Reveals a coupon by its benefit's id, such as a holding's ``Holding/benefitId`` after a
  /// cooldown.
  public func reveal(benefitId: String) async throws -> RevealResult {
    switch try await session.decodeOrProblem(
      WireRevealResult.self, .post("benefits", try Session.pathId(benefitId), "reveal"))
    {
    case .success(let answer):
      return try answer.model()
    case .failure(let problem):
      guard let reason = RevealUnavailableReason(problem) else {
        throw session.error(for: problem)
      }
      return .unavailable(reason)
    }
  }

  /// What the user holds, newest first.
  ///
  /// - Parameter pageSize: Up to this many entries per page, 1 to 100: a smaller size counts as
  ///   1, a larger one as 100. `nil` for VeraHub's default of 50.
  public func holdings(pageSize: Int? = nil) -> PagedList<HoldingEntry> {
    PagedList { [self] cursor in
      var query = Endpoint.benefitKinds + Endpoint.limit(pageSize)
      if let cursor { query.append(URLQueryItem(name: "cursor", value: cursor)) }
      let page = try await session.decode(WireHoldingList.self, .get("holdings", query: query))
      return (
        page.items.readable("the holdings", log: session.log).compactMap(\.model), page.nextCursor
      )
    }
  }

  // MARK: Consent and offer views

  /// Passes a change of the user's consent. The client sends it to VeraHub and, without
  /// analytics consent, stops counting offer views and drops those not yet sent.
  public func updateConsent(_ consent: Consent) {
    views.setAnalytics(consent.analytics)
    pipeline.setConsent(consent)
  }

  /// Reports that an offer of a list became at least half visible.
  ///
  /// An offer that stays visible for one second counts as one view, once per feed load. Report
  /// ``offerBecameHidden(_:)`` when less than half of it is visible again.
  public func offerBecameVisible(_ offer: Offer) {
    views.becameVisible(offer)
  }

  /// Reports that less than half of an offer is visible again.
  public func offerBecameHidden(_ offer: Offer) {
    views.becameHidden(offer)
  }

  // MARK: Ending

  /// Ends the client when its user signs out or another user signs in: drops the token, the
  /// offer views not yet sent, and the timers. Later calls throw ``VeraHubError/Kind/signedOut``.
  public func signOut() {
    views.end()
    let session = session
    Task { [pipeline] in
      await pipeline.end()
      await session.end()
    }
    session.markEnded()
  }

  /// Sends the queue when the app goes to the background. By the notification's name, so the
  /// SDK needs no UIKit and no main actor for it.
  private func observeBackground() {
    #if os(iOS) || os(tvOS) || os(visionOS)
      let token = NotificationCenter.default.addObserver(
        forName: Notification.Name("UIApplicationDidEnterBackgroundNotification"), object: nil,
        queue: nil
      ) { [weak self] _ in
        self?.wentToBackground()
      }
      observer.withLock { $0 = Observer(token: token) }
    #endif
  }

  /// The system's background time where the system suspends a backgrounded app.
  private static var systemBackgroundTime: (any BackgroundTime)? {
    #if os(iOS) || os(tvOS) || os(visionOS)
      SystemBackgroundTime()
    #else
      nil
    #endif
  }

  /// Sends the queued views when the app went to the background, in the time the system grants
  /// for it, and gives that time back when the send is over or cut it off when the time runs out.
  /// Without views to send it asks for no time, and still sends what else is pending, such as an
  /// unsent consent.
  func wentToBackground() {
    // A signed-out client ends its pipeline in a task; this holds from the call on.
    guard !session.isEnded else { return }
    Task { [pipeline, backgroundTime, session] in
      guard let backgroundTime else {
        await pipeline.flush()
        return
      }
      guard await pipeline.hasViewsToSend() else {
        await pipeline.flush()
        return
      }
      guard !session.isEnded else { return }
      // The send starts once the time is asked for, unless the time ran out or was refused
      // already, and either cancels it: its views stay queued without counting a failure, where
      // a request iOS suspends would fail when the app returns.
      let send = Locked<(expired: Bool, task: Task<Void, Never>?)>((false, nil))
      let claim = BackgroundClaim(backgroundTime) {
        send.withLock { state -> Task<Void, Never>? in
          state.expired = true
          return state.task
        }?.cancel()
      }
      let task = send.withLock { state -> Task<Void, Never>? in
        guard !state.expired else { return nil }
        state.task = Task { await pipeline.flush() }
        return state.task
      }
      await task?.value
      claim.end()
    }
  }
}

/// A notification observer's token, which `NotificationCenter` uses from any thread.
private struct Observer: @unchecked Sendable {
  let token: any NSObjectProtocol
}
