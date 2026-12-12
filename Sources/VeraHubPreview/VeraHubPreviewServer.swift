import Foundation
import VeraHub

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

/// A stand-in for VeraHub whose ``client`` answers from sample data, with no network and no
/// backend: to build and preview screens before your backend issues tokens. It records what the
/// client sends it (``sentViews``).
///
/// The sample data are the publisher spec's examples, the fixtures every VeraHub SDK is tested
/// against. Codes start with `PREVIEW-` and work in no shop. Use it in debug builds, SwiftUI
/// previews, and tests only; a release build should not link this module.
///
/// ```swift
/// #Preview {
///   OfferList(client: VeraHubPreviewServer(benefitKinds: [.coupon]).client)
/// }
/// ```
public final class VeraHubPreviewServer: Sendable {
  /// What a reveal answers in the preview.
  public enum RevealBehaviour: Sendable, Hashable {
    /// A coupon the user holds no code of gives them a new one,
    /// ``VeraHub/RevealResult/revealed(_:created:)`` with `created` `true`. One they hold a code
    /// of, such as the sample's coupon with a waiting period, answers that code with `created`
    /// `false`, as a deployment does.
    case succeed
    /// Every reveal of a coupon the user holds no code of answers as if the coupon were
    /// unavailable for this reason; one they hold a code of answers that code, as on a deployment.
    /// ``VeraHub/RevealUnavailableReason/other`` answers a refusal this SDK version does not know.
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
  private let transport: PreviewTransport

  /// Creates a preview client.
  ///
  /// - Parameters:
  ///   - benefitKinds: The benefit kinds your screens show, as you state them for the client.
  ///   - userId: The end user the client acts for.
  ///   - consent: The consent the user has given.
  ///   - reveal: What a reveal answers.
  ///   - latency: Seconds each answer takes, to show your loading states.
  public convenience init(
    benefitKinds: Set<BenefitKind>,
    userId: String = "preview-user",
    consent: Consent = Consent(analytics: true, personalisation: true),
    reveal: RevealBehaviour = .succeed,
    latency: Double = 0.3
  ) {
    self.init(
      benefitKinds: benefitKinds, userId: userId, consent: consent, reveal: reveal,
      latency: latency, clock: nil)
  }

  package init(
    benefitKinds: Set<BenefitKind>, userId: String, consent: Consent, reveal: RevealBehaviour,
    latency: Double, clock: (any SDKClock)?
  ) {
    let transport = PreviewTransport(reveal: reveal, latency: latency, now: clock?.now() ?? Date())
    self.transport = transport
    client = VeraHubClient(
      userId: userId, benefitKinds: benefitKinds, consent: consent,
      token: { _ in "preview-token" }, transport: transport, clock: clock)
  }

  /// The offer views the client has sent so far: offers your app reported visible for a second.
  ///
  /// A view appears only after the one-second timer and the client's next send, up to about six
  /// seconds after the offer became visible.
  public var sentViews: [SentView] { transport.sentViews }
}
