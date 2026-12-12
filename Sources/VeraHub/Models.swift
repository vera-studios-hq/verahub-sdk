import Foundation

/// An end user's consent, as the app has collected it.
public struct Consent: Sendable, Hashable {
  /// Whether the user's activity may be measured. Without it, no offer view leaves the device.
  public var analytics: Bool
  /// Whether offers may be personalised to the user.
  public var personalisation: Bool

  public init(analytics: Bool, personalisation: Bool) {
    self.analytics = analytics
    self.personalisation = personalisation
  }
}

/// A kind of benefit an offer can carry. State the kinds your screens show when you create the
/// client; a later SDK version can add kinds, which reach only an app that states them.
public struct BenefitKind: Sendable, Hashable, CustomStringConvertible {
  /// The kind's name in the API.
  public let rawValue: String
  init(rawValue: String) { self.rawValue = rawValue }

  /// Coupons: a code to enter at the brand's checkout (``Offer/coupons``).
  public static let coupon = BenefitKind(rawValue: "coupon")

  public var description: String { rawValue }
}

/// An image on the web with its size in pixels. Its URL is absolute and immutable: load it
/// unaltered. (Not named `Image`, so it does not clash with SwiftUI's.)
public struct RemoteImage: Sendable, Hashable {
  public let url: URL
  public let width: Int
  public let height: Int
}

/// The brand behind an offer.
public struct Brand: Sendable, Hashable {
  /// Up to 40 characters.
  public let name: String
  /// Square, 512 × 512, on an opaque background.
  public let logo: RemoteImage
  /// 3:1, 768 × 256, on an opaque background; fall back to ``logo``.
  public let logoWide: RemoteImage?
}

/// One image of an offer in three ratios; use the one your layout needs.
public struct OfferImages: Sendable, Hashable {
  /// 16:9, 1600 × 900.
  public let wide: RemoteImage
  /// 1:1, 1080 × 1080.
  public let square: RemoteImage
  /// 3:4, 1080 × 1440.
  public let tall: RemoteImage
}

/// A category an offer belongs to.
public struct OfferCategory: Sendable, Hashable {
  /// A stable key such as `sports-outdoors`, never changed or reused. Keys can be added and
  /// retired: map the keys you know to your own icons and show a fallback for others.
  public let key: String
  /// The German name, which can change.
  public let name: String
}

/// A category with the number of offers listed in it, from ``VeraHubClient/categories()``.
public struct CategorySummary: Sendable, Hashable, Identifiable {
  /// A stable key such as `sports-outdoors`; pass it to ``VeraHubClient/offers(category:)``.
  public let key: String
  /// The German name, which can change.
  public let name: String
  /// How many offers ``VeraHubClient/offers(category:)`` lists for it; hide a category with 0.
  public let offerCount: Int

  public var id: String { key }
}

/// An offer of a brand, with its coupons.
///
/// Its texts can differ per user and per request: do not keep them across users. Texts are
/// German plain text.
public struct Offer: Sendable, Hashable, Identifiable {
  public let id: String
  public let brand: Brand
  /// The short value, up to 16 characters, such as "bis zu 25 %".
  public let valueText: String
  /// Up to 60 characters.
  public let title: String
  /// Up to 100 characters.
  public let subline: String?
  /// Plain text, up to 600 characters.
  public let description: String
  public let images: OfferImages
  /// One to three, the main category first.
  public let categories: [OfferCategory]
  /// The coupons the user can get from the offer, in VeraHub's order; empty unless the client
  /// states ``BenefitKind/coupon``.
  public let coupons: [Coupon]
  /// The feed load the offer was listed in, which its views and its detail name.
  let feed: FeedLoad?

  /// The id of the list load the offer came from; `nil` for an offer not taken from a list.
  /// Opaque: do not parse it. Keep it with the offer's id when your detail screen gets only plain
  /// values, and pass both to ``VeraHubClient/offerDetail(offerId:feedId:)``, so the open is
  /// traced to that list; in that detail's offer it is the `feedId` passed.
  public var feedId: String? { feed?.id }
}

/// One load of an offer list from its first page: its id, the same on every page, and when the
/// SDK loaded it; `nil` for a `feedId` the app passed, whose load time the SDK does not know.
struct FeedLoad: Sendable, Hashable {
  let id: String
  let loadedAt: Date?

  /// A load of unknown time counts as expired, so its views are never counted.
  func isExpired(at now: Date) -> Bool {
    guard let loadedAt else { return true }
    return now.timeIntervalSince(loadedAt) >= ViewTracker.feedLifetime
  }

  // One id is one load: an offer opened by its id and feedId equals the same offer from the list.
  static func == (lhs: FeedLoad, rhs: FeedLoad) -> Bool { lhs.id == rhs.id }
  func hash(into hasher: inout Hasher) { hasher.combine(id) }
}

/// Where a tap on a coupon or a coupon code leads.
public struct ClickOut: Sendable, Hashable {
  /// Open it unaltered in the system browser or an in-app browser tab (`SFSafariViewController`),
  /// never in a web view. Valid as long as the app shows the offer; fetch it again with the offer.
  public let url: URL
}

/// A coupon of an offer: the user reveals it to get a code.
public struct Coupon: Sendable, Hashable, Identifiable {
  public let id: String
  /// Up to 60 characters.
  public let title: String
  /// The short value, up to 16 characters, such as "25 %".
  public let valueText: String
  /// What applies to it, up to 500 characters. Make it reachable before the user reveals it.
  public let conditions: String?
  /// When it can no longer be revealed; `nil` while no end is set.
  public let endsAt: Date?
  /// While the user waits for a new code, when they can reveal it for one; `nil` when a reveal
  /// answers at once. Their latest code is in ``OfferDetail/couponCodes``.
  public let nextRevealAt: Date?
  /// Where a tap leads.
  public let clickOut: ClickOut
  /// The feed load of the offer it came with, which its reveal names.
  let feed: FeedLoad?
}

/// An offer with the user's coupon codes from it, from ``VeraHubClient/offerDetail(for:)``.
public struct OfferDetail: Sendable, Hashable {
  /// The offer in the same shape as in the list.
  public let offer: Offer
  /// The user's coupon codes from the offer, newest first, also from coupons no longer in
  /// `offer.coupons`. Show a code from here; reveal only when the user asks for one.
  public let couponCodes: [CouponCode]
}

/// A coupon code the user got from one reveal. It has the same shape wherever it appears; its
/// texts are read when it is fetched, so a correction reaches it.
public struct CouponCode: Sendable, Hashable, Identifiable {
  public let id: String
  /// The code to enter at the brand's checkout. Show it unaltered.
  public let code: String
  /// When the user got it.
  public let revealedAt: Date
  /// When it stops working at the brand's shop; `nil` if it never does.
  public let expiresAt: Date?
  /// Whether ``expiresAt`` has passed. Expired codes stay listed; hide them if you like.
  public let isExpired: Bool
  /// Where a tap leads.
  public let clickOut: ClickOut
  /// The coupon it came from.
  public let coupon: CouponCodeCoupon
  /// The offer it came from.
  public let offer: CouponCodeOffer
}

/// The coupon a coupon code came from.
public struct CouponCodeCoupon: Sendable, Hashable, Identifiable {
  /// The coupon's id; pass it to ``VeraHubClient/reveal(couponId:)`` for a new code once
  /// ``nextRevealAt`` has passed.
  public let id: String
  public let title: String
  public let valueText: String
  public let conditions: String?
  public let endsAt: Date?
  /// While the user waits for a new code, when they can reveal the coupon for one.
  public let nextRevealAt: Date?
}

/// The offer a coupon code came from.
public struct CouponCodeOffer: Sendable, Hashable, Identifiable {
  public let id: String
  /// Whether the offer is listed for the user now, so its detail can be opened.
  public let isListed: Bool
  public let brand: Brand
}
