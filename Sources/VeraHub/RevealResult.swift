import Foundation

/// What revealing a coupon gave the user, from ``VeraHubClient/reveal(_:)``.
///
/// While the SDK's version is `0.x`, a minor version can add a case here and to
/// ``RevealUnavailableReason``; whether they stay closed is decided before `1.0`.
public enum RevealResult: Sendable, Hashable {
  /// The user's coupon code. `created` is `true` when this reveal gave it to them, and `false`
  /// when they held it already: a code they keep for good, or their latest while they wait for a
  /// new one (``CouponCodeCoupon/nextRevealAt``). A retry after a lost answer also gives `false`,
  /// so show both alike.
  case revealed(CouponCode, created: Bool)
  /// The user cannot get a code of the coupon now.
  case unavailable(RevealUnavailableReason)

  /// The user's coupon code, unless it is ``unavailable(_:)``.
  public var couponCode: CouponCode? {
    switch self {
    case .revealed(let couponCode, _): couponCode
    case .unavailable: nil
    }
  }
}

/// Why a coupon cannot be revealed now.
public enum RevealUnavailableReason: Sendable, Hashable {
  /// No codes are left.
  case soldOut
  /// The coupon is not available to your app right now.
  case quotaReached
  /// The coupon is not offered to this user now, such as one that has ended.
  case notAvailable
  /// A reason this SDK version does not know; treat it like ``notAvailable``.
  case other
}
