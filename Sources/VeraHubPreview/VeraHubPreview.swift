import Foundation
import VeraHub

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

/// A ``VeraHub/VeraHubClient`` that answers from sample data, with no network and no backend: to
/// build and preview screens before your backend issues tokens.
///
/// The sample data are the publisher spec's examples, the fixtures every VeraHub SDK is tested
/// against. Codes start with `PREVIEW-` and work in no shop. Use it in debug builds, SwiftUI
/// previews, and tests only; a release build should not link this module.
///
/// ```swift
/// #Preview {
///   OfferList(client: VeraHubPreview().client)
/// }
/// ```
public final class VeraHubPreview: Sendable {
  /// What a reveal answers in the preview.
  public enum RevealBehaviour: Sendable, Hashable {
    /// A benefit the user does not hold gives them a new code. One they hold answers as a
    /// deployment does: ``VeraHub/RevealResult/cooldown(_:nextRevealAt:)`` with the held code
    /// while a new one is still to come, as for the sample's held benefit, and
    /// ``VeraHub/RevealResult/alreadyHeld(_:nextRevealAt:)`` otherwise.
    case succeed
    /// Every reveal answers as if the benefit were unavailable for this reason.
    case unavailable(RevealUnavailableReason)
    /// Every reveal is refused as one over the user's reveal limit: it throws a
    /// ``VeraHub/VeraHubError`` of the kind ``VeraHub/VeraHubError/Kind/rateLimited`` whose
    /// ``VeraHub/VeraHubError/retryAfter`` is this many seconds, rounded up to whole seconds as
    /// VeraHub sends it and kept between 1 second and a day.
    ///
    /// A deployment's reveal wait can be up to 60 seconds. Choose more than 10 to see the state
    /// your users reach: the call throws at once. The client waits out 10 seconds or less itself
    /// and tries again, so with such a wait the call takes about twice it and then throws, where
    /// a deployment usually answers after the wait.
    case rateLimited(retryAfter: TimeInterval)
  }

  /// An offer view the client sent, as VeraHub would have received it.
  public struct SentView: Sendable, Hashable {
    public let offerId: String
    public let feedId: String
    public let occurredAt: Date
  }

  /// The client to pass to your screens.
  public let client: VeraHubClient
  private let server: PreviewServer

  /// Creates a preview client.
  ///
  /// - Parameters:
  ///   - userId: The end user the client acts for.
  ///   - consent: The consent the user has given.
  ///   - reveal: What a reveal answers.
  ///   - latency: Seconds each answer takes, to show your loading states.
  public convenience init(
    userId: String = "preview-user",
    consent: Consent = Consent(analytics: true, personalisation: true),
    reveal: RevealBehaviour = .succeed,
    latency: Double = 0.3
  ) {
    self.init(
      userId: userId, consent: consent, reveal: reveal, latency: latency, clock: nil)
  }

  package init(
    userId: String, consent: Consent, reveal: RevealBehaviour, latency: Double,
    clock: (any SDKClock)?
  ) {
    let server = PreviewServer(reveal: reveal, latency: latency, now: clock?.now() ?? Date())
    self.server = server
    client = VeraHubClient(
      userId: userId, consent: consent, token: { _ in "preview-token" }, transport: server,
      clock: clock)
  }

  /// The offer views the client has sent so far: offers your app reported visible for a second.
  ///
  /// A view appears only after the one-second timer and the client's next send, up to about six
  /// seconds after the offer became visible.
  public var sentViews: [SentView] { server.sentViews }
}
