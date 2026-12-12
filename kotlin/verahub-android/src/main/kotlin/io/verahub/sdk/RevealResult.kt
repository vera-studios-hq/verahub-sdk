package io.verahub.sdk

/**
 * What revealing a coupon gave the user, from [VeraHubClient.reveal].
 *
 * While the SDK's version is `0.x`, a minor version can add a subtype here and to
 * [RevealUnavailableReason]; whether they stay closed is decided before `1.0`.
 */
public sealed class RevealResult {
  /** The user's coupon code from the coupon, unless it is [Unavailable]. */
  public abstract val couponCode: CouponCode?

  /**
   * The user's coupon code. [created] is `true` when this request gave it to them, and `false` when
   * they held it already: a code that blocks a new one, held for good or the latest while they wait
   * for a new one ([CouponCodeCoupon.nextRevealAt]), or the answer to a retry after a lost answer.
   * Show both alike.
   */
  public data class Revealed(
    override val couponCode: CouponCode,
    public val created: Boolean,
  ) : RevealResult()

  /** The user cannot get a code of the coupon now. */
  public data class Unavailable(
    public val reason: RevealUnavailableReason,
  ) : RevealResult() {
    override val couponCode: CouponCode?
      get() = null
  }
}

/** Why a coupon cannot be revealed now. */
public sealed class RevealUnavailableReason {
  /** No codes are left. */
  public data object SoldOut : RevealUnavailableReason()

  /** The coupon is not available to your app right now. */
  public data object QuotaReached : RevealUnavailableReason()

  /** The coupon exists but is not for this user now, for example because it has ended. */
  public data object NotAvailable : RevealUnavailableReason()

  /** A reason this SDK version does not know; treat it like [NotAvailable]. */
  public data object Other : RevealUnavailableReason()
}
