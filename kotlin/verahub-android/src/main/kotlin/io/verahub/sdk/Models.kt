package io.verahub.sdk

import java.time.Duration
import java.time.Instant

/** An end user's consent, as the app has collected it. */
public data class Consent(
  /** Whether the user's activity may be measured. Without it, no offer view leaves the device. */
  public val analytics: Boolean,
  /** Whether offers may be personalised to the user. */
  public val personalisation: Boolean,
)

/**
 * A kind of benefit. State the kinds your screens show when you create the client: VeraHub sends
 * nothing of a kind you did not state, so a kind a later SDK version knows never reaches an app
 * built before it.
 */
public class BenefitKind internal constructor(public val rawValue: String) {
  override fun equals(other: Any?): Boolean = other is BenefitKind && other.rawValue == rawValue

  override fun hashCode(): Int = rawValue.hashCode()

  override fun toString(): String = rawValue

  public companion object {
    /** Coupons: a code to enter at the brand's checkout, in [Offer.coupons]. */
    @JvmField public val COUPON: BenefitKind = BenefitKind("coupon")
  }
}

/**
 * An image on the web with its size in pixels. Its URL is absolute and immutable: load it
 * unaltered.
 */
public data class RemoteImage
internal constructor(
  public val url: String,
  public val width: Int,
  public val height: Int,
)

/** The brand behind an offer. */
public data class Brand
internal constructor(
  /** Up to 40 characters. */
  public val name: String,
  /** Square, 512 × 512, on an opaque background. */
  public val logo: RemoteImage,
  /** 3:1, 768 × 256, on an opaque background; fall back to [logo]. */
  public val logoWide: RemoteImage?,
)

/** One image of an offer in three ratios; use the one your layout needs. */
public data class OfferImages
internal constructor(
  /** 16:9, 1600 × 900. */
  public val wide: RemoteImage,
  /** 1:1, 1080 × 1080. */
  public val square: RemoteImage,
  /** 3:4, 1080 × 1440. */
  public val tall: RemoteImage,
)

/** A category an offer belongs to. */
public data class OfferCategory
internal constructor(
  /**
   * A stable key such as `sports-outdoors`, never changed or reused. Keys can be added and retired:
   * map the keys you know to your own icons and show a fallback for others.
   */
  public val key: String,
  /** The German name, which can change. */
  public val name: String,
)

/** A category with the number of offers listed in it, from [VeraHubClient.categories]. */
public data class CategorySummary
internal constructor(
  /** A stable key such as `sports-outdoors`; pass it to [VeraHubClient.offers]. */
  public val key: String,
  /** The German name, which can change. */
  public val name: String,
  /** How many offers [VeraHubClient.offers] lists for it; hide a category with 0. */
  public val offerCount: Int,
)

/**
 * A coupon of an offer: a code to enter at the brand's checkout, which the user gets with
 * [VeraHubClient.reveal].
 */
public data class Coupon
internal constructor(
  public val id: String,
  /** Up to 60 characters. */
  public val title: String,
  /** The short value, up to 16 characters, such as "25 %". */
  public val valueText: String,
  /** What applies to it, up to 500 characters. Make it reachable before the user reveals it. */
  public val conditions: String?,
  /** When it can no longer be revealed; `null` while no end is set. */
  public val endsAt: Instant?,
  /**
   * While the user waits for a new code, when they can get one; `null` when a reveal answers at
   * once. Their latest code is among the offer detail's [OfferDetail.couponCodes].
   */
  public val nextRevealAt: Instant?,
  /** Where a tap leads. */
  public val clickOut: ClickOut,
  /** The feed load of the offer it came with, which its reveal names. */
  internal val feed: FeedLoad?,
)

/**
 * An offer of a brand, with its coupons.
 *
 * Its texts can differ per user and per request: do not keep them across users. Texts are German
 * plain text.
 */
public data class Offer
internal constructor(
  public val id: String,
  public val brand: Brand,
  /** The short value, up to 16 characters, such as "bis zu 25 %". */
  public val valueText: String,
  /** Up to 60 characters. */
  public val title: String,
  /** Up to 100 characters. */
  public val subline: String?,
  /** Plain text, up to 600 characters. */
  public val description: String,
  public val images: OfferImages,
  /** One to three, the main category first. */
  public val categories: List<OfferCategory>,
  /**
   * Every coupon the user can get from the offer, in VeraHub's order; empty unless the client
   * states [BenefitKind.COUPON].
   */
  public val coupons: List<Coupon>,
  /** The feed load the offer was listed in, which its views and its detail name. */
  internal val feed: FeedLoad?,
) {
  /**
   * The id of the list load the offer came from; `null` for an offer not taken from a list. Opaque:
   * do not parse it. Keep it with the offer's id when your detail screen gets only plain values,
   * and pass both to [VeraHubClient.offerDetail], so the open is traced to that list; in that
   * detail's offer it is the `feedId` passed.
   */
  public val feedId: String?
    get() = feed?.id
}

/**
 * One load of an offer list from its first page: its id, the same on every page, and when the SDK
 * loaded it; `null` for a `feedId` the app passed, whose load time the SDK does not know.
 */
internal class FeedLoad(val id: String, val loadedAt: Instant?) {
  /** A load of unknown time counts as expired, so its views are never counted. */
  fun isExpired(now: Instant): Boolean =
    loadedAt == null || Duration.between(loadedAt, now) >= FEED_LIFETIME

  // One id is one load: an offer opened by its id and feedId equals the same offer from the list.
  override fun equals(other: Any?): Boolean = other is FeedLoad && other.id == id

  override fun hashCode(): Int = id.hashCode()

  override fun toString(): String = "FeedLoad(id=$id, loadedAt=$loadedAt)"

  companion object {
    /**
     * How long after a feed load its views are counted. The API takes views up to 24 hours after
     * the load, counted from its own clock; the margin covers that and time in the queue.
     */
    val FEED_LIFETIME: Duration = Duration.ofHours(23)
  }
}

/** Where a tap on a coupon or a coupon code leads. */
public data class ClickOut
internal constructor(
  /**
   * Open it unaltered in the system browser or a Custom Tab, never in a `WebView`. Valid as long as
   * the app shows the offer; fetch it again with the offer.
   */
  public val url: String,
)

/** An offer with the user's coupon codes from it, from [VeraHubClient.offerDetail]. */
public data class OfferDetail
internal constructor(
  /** The offer in the same shape as in the list. */
  public val offer: Offer,
  /**
   * The coupon codes the user holds from the offer, newest first, also from coupons no longer among
   * its [Offer.coupons]. Show a code from here; reveal only when the user asks for a new one.
   */
  public val couponCodes: List<CouponCode>,
)

/**
 * What the user got from one reveal of a coupon: the same on every route. Its texts are read when
 * it is fetched, so a correction reaches it.
 */
public data class CouponCode
internal constructor(
  public val id: String,
  /** The code to enter at the brand's checkout. Show it unaltered. */
  public val code: String,
  /** When the user got it. */
  public val revealedAt: Instant,
  /** When it stops working at the brand's shop; `null` if it never does. */
  public val expiresAt: Instant?,
  /** Whether [expiresAt] has passed. Expired codes stay listed; hide them if you like. */
  public val isExpired: Boolean,
  /** Where a tap leads. */
  public val clickOut: ClickOut,
  /** The coupon it came from. */
  public val coupon: CouponCodeCoupon,
  /** The offer it came from. */
  public val offer: CouponCodeOffer,
)

/** The coupon a coupon code came from. */
public data class CouponCodeCoupon
internal constructor(
  /** The coupon's id; pass it to [VeraHubClient.reveal] for a new code after [nextRevealAt]. */
  public val id: String,
  /** Up to 60 characters. */
  public val title: String,
  /** The short value, up to 16 characters, such as "25 %". */
  public val valueText: String,
  /** What applies to it, up to 500 characters. */
  public val conditions: String?,
  /** When it can no longer be revealed; `null` while no end is set. */
  public val endsAt: Instant?,
  /** While the user waits for a new code, when they can get one. */
  public val nextRevealAt: Instant?,
)

/** The offer a coupon code came from. */
public data class CouponCodeOffer
internal constructor(
  public val id: String,
  /** Whether the offer is listed for the user now, so its detail can be opened. */
  public val isListed: Boolean,
  public val brand: Brand,
)
