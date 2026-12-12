package io.verahub.sdk

import kotlin.time.Duration

/**
 * What the client's calls throw. Branch on [kind]; show users your own words, not [message], which
 * is for developers.
 *
 * A reveal that does not give the user a coupon code is not an exception: it is a [RevealResult].
 * An exception thrown by your token callback is rethrown unchanged by the call that needed the
 * token, except a cancellation of its own, which is [Kind.UNEXPECTED]; the client calls the
 * callback again for a later call, and, after growing pauses, for its own background sends.
 */
public class VeraHubException
internal constructor(
  /** What went wrong, as a value to branch on. */
  public val kind: Kind,
  /** What happened and what to do, in English, for developers. */
  override val message: String,
  /** The id of the request VeraHub answered, to quote when reporting a problem. */
  public val requestId: String? = null,
  /** The HTTP status VeraHub answered with, if it answered. */
  public val status: Int? = null,
  /** The problem code VeraHub answered with, if any. */
  public val problemCode: String? = null,
  /**
   * How long VeraHub asked to wait before trying again, if its last answer named a wait (at most a
   * day): after too many reveals in a short time, it can be up to a minute.
   */
  public val retryAfter: Duration? = null,
  cause: Throwable? = null,
  internal val badToken: Boolean = false,
) : Exception(message, cause) {
  /**
   * What went wrong. New kinds can be added in a minor version, so a `when` over them needs an
   * `else` branch.
   */
  public class Kind private constructor(private val name: String) {
    override fun toString(): String = name

    public companion object {
      /** The device has no connection to the internet. Try again once it has. */
      @JvmField public val NO_CONNECTION: Kind = Kind("NO_CONNECTION")

      /**
       * VeraHub cannot answer right now, also after retrying. Try again later, after
       * [VeraHubException.retryAfter] when it is set.
       */
      @JvmField public val SERVICE_UNAVAILABLE: Kind = Kind("SERVICE_UNAVAILABLE")

      /**
       * VeraHub is limiting requests, such as reveals tapped many times in a short time. Try again
       * after [VeraHubException.retryAfter]. A token VeraHub refuses again and again is limited
       * too; the message says so.
       */
      @JvmField public val RATE_LIMITED: Kind = Kind("RATE_LIMITED")

      /** The client was signed out with [VeraHubClient.signOut]. Create a new one. */
      @JvmField public val SIGNED_OUT: Kind = Kind("SIGNED_OUT")

      /**
       * The user no longer exists at VeraHub: your backend deleted them. Create a new client once
       * your backend has a token for them again.
       */
      @JvmField public val USER_DELETED: Kind = Kind("USER_DELETED")

      /**
       * The token your callback returned belongs to another user than the client's `userId`.
       * Nothing was shown; the next call asks your callback for a token again.
       */
      @JvmField public val USER_MISMATCH: Kind = Kind("USER_MISMATCH")

      /** The offer is no longer listed for the user. Reload the list. */
      @JvmField public val OFFER_NOT_FOUND: Kind = Kind("OFFER_NOT_FOUND")

      /** No coupon has this id. Reload the offer. */
      @JvmField public val COUPON_NOT_FOUND: Kind = Kind("COUPON_NOT_FOUND")

      /** The user holds no coupon code with this id. Reload the user's coupon codes. */
      @JvmField public val COUPON_CODE_NOT_FOUND: Kind = Kind("COUPON_CODE_NOT_FOUND")

      /**
       * VeraHub can no longer continue this list. Start a new one with [VeraHubClient.offers] or
       * [VeraHubClient.couponCodes].
       */
      @JvmField public val LIST_EXPIRED: Kind = Kind("LIST_EXPIRED")

      /** This SDK version is no longer served. Update the app's VeraHub SDK. */
      @JvmField public val SDK_UNSUPPORTED: Kind = Kind("SDK_UNSUPPORTED")

      /**
       * The client is set up wrongly: an invalid `userId`, no benefit kind stated, a token callback
       * that returns an empty value or one with characters a token cannot have, or tokens VeraHub
       * refuses, such as tokens of another environment. The message says which.
       */
      @JvmField public val MISCONFIGURED: Kind = Kind("MISCONFIGURED")

      /**
       * VeraHub answered something this SDK version does not understand, or the request failed in a
       * way no retry can pass, such as a certificate the device does not trust or a token callback
       * cancelled by its own timeout. Quote the request id, if there is one, when reporting it.
       */
      @JvmField public val UNEXPECTED: Kind = Kind("UNEXPECTED")
    }
  }

  override fun toString(): String {
    var text = "VeraHubException.$kind: $message"
    if (status != null) text += " (status $status" + (problemCode?.let { ", $it" } ?: "") + ")"
    if (retryAfter != null) text += " (retry after ${retryAfter.inWholeSeconds} s)"
    if (requestId != null) text += " [request $requestId]"
    return text
  }
}
