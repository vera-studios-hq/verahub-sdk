package io.verahub.sdk

import java.time.Instant

/**
 * What revealing a benefit gave the user, from [VeraHubClient.reveal].
 *
 * While the SDK's version is `0.x`, a minor version can add a subtype here and to
 * [RevealUnavailableReason]; whether they stay closed is decided before `1.0`.
 */
public sealed class RevealResult {
  /** The holding the user has from the benefit, unless it is [Unavailable]. */
  public abstract val holding: Holding?

  /**
   * The user received the holding now. [nextRevealAt] is when they can reveal the benefit for a new
   * code, `null` when they never can.
   */
  public data class Revealed(
    override val holding: Holding,
    public val nextRevealAt: Instant?,
  ) : RevealResult()

  /** The user held it already; it is returned again. */
  public data class AlreadyHeld(
    override val holding: Holding,
    public val nextRevealAt: Instant?,
  ) : RevealResult()

  /** The user gets a new code only from [nextRevealAt]; the holding is their latest. */
  public data class Cooldown(
    override val holding: Holding,
    public val nextRevealAt: Instant,
  ) : RevealResult()

  /** The user cannot get the benefit now. */
  public data class Unavailable(
    public val reason: RevealUnavailableReason,
  ) : RevealResult() {
    override val holding: Holding?
      get() = null
  }
}

/** Why a benefit cannot be revealed now. */
public sealed class RevealUnavailableReason {
  /** No codes are left. */
  public data object SoldOut : RevealUnavailableReason()

  /** The benefit is not available to your app right now. */
  public data object QuotaReached : RevealUnavailableReason()

  /** The benefit is not offered to this user now. */
  public data object NotAvailable : RevealUnavailableReason()

  /** The user has reached a limit for the benefit; [until] is when it lifts, if known. */
  public data class LimitReached(public val until: Instant?) : RevealUnavailableReason()

  /** A reason this SDK version does not know; treat it like [NotAvailable]. */
  public data object Other : RevealUnavailableReason()
}
