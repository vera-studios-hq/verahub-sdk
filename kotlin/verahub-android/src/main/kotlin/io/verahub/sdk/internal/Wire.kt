package io.verahub.sdk.internal

import io.verahub.sdk.Brand
import io.verahub.sdk.CategorySummary
import io.verahub.sdk.ClickOut
import io.verahub.sdk.Coupon
import io.verahub.sdk.CouponCode
import io.verahub.sdk.CouponCodeCoupon
import io.verahub.sdk.CouponCodeOffer
import io.verahub.sdk.FeedLoad
import io.verahub.sdk.Offer
import io.verahub.sdk.OfferCategory
import io.verahub.sdk.OfferDetail
import io.verahub.sdk.OfferImages
import io.verahub.sdk.RemoteImage
import io.verahub.sdk.RevealUnavailableReason
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

// The JSON of the publisher API, kept apart from the public types so this layer can change, or be
// generated, without changing what apps see. Unknown fields are ignored; requests carry only the
// fields the spec names, and leave an optional field out rather than sending null.

internal object Wire {
  fun image(json: JsonObject): RemoteImage =
    RemoteImage(url = json.url("url"), width = json.int("width"), height = json.int("height"))

  fun brand(json: JsonObject): Brand =
    Brand(
      name = json.string("name"),
      logo = image(json.obj("logo")),
      // An optional image this device cannot read is left out, as if it had none.
      logoWide =
        try {
          json.objOrNull("logoWide")?.let(::image)
        } catch (e: WireException) {
          null
        },
    )

  private fun coupon(json: JsonObject, feed: FeedLoad?): Coupon =
    Coupon(
      id = json.string("id"),
      title = json.string("title"),
      valueText = json.string("valueText"),
      conditions = json.stringOrNull("conditions"),
      endsAt = json.instantOrNull("endsAt"),
      nextRevealAt = json.instantOrNull("nextRevealAt"),
      clickOut = clickOut(json.obj("clickOut")),
      feed = feed,
    )

  fun offer(json: JsonObject, feed: FeedLoad?, log: Log): Offer {
    val images = json.obj("images")
    return Offer(
      id = json.string("id"),
      brand = brand(json.obj("brand")),
      valueText = json.string("valueText"),
      title = json.string("title"),
      subline = json.stringOrNull("subline"),
      description = json.string("description"),
      images =
        OfferImages(
          wide = image(images.obj("wide")),
          square = image(images.obj("square")),
          tall = image(images.obj("tall")),
        ),
      categories =
        json.array("categories").map {
          val category = JsonRead.obj(it, "a category")
          OfferCategory(key = category.string("key"), name = category.string("name"))
        },
      // One coupon this SDK version cannot read is skipped, not the offer.
      coupons = json.array("coupons").readable("an offer's coupons", log) { coupon(it, feed) },
      feed = feed,
    )
  }

  fun category(json: JsonObject): CategorySummary =
    CategorySummary(
      key = json.string("key"),
      name = json.string("name"),
      offerCount = json.int("offerCount"),
    )

  private fun clickOut(json: JsonObject): ClickOut = ClickOut(url = json.url("url"))

  fun couponCode(json: JsonObject): CouponCode {
    val coupon = json.obj("coupon")
    val offer = json.obj("offer")
    return CouponCode(
      id = json.string("id"),
      code = json.string("code"),
      revealedAt = json.instant("revealedAt"),
      expiresAt = json.instantOrNull("expiresAt"),
      isExpired = json.bool("expired"),
      clickOut = clickOut(json.obj("clickOut")),
      coupon =
        CouponCodeCoupon(
          id = coupon.string("id"),
          title = coupon.string("title"),
          valueText = coupon.string("valueText"),
          conditions = coupon.stringOrNull("conditions"),
          endsAt = coupon.instantOrNull("endsAt"),
          nextRevealAt = coupon.instantOrNull("nextRevealAt"),
        ),
      offer =
        CouponCodeOffer(
          id = offer.string("id"),
          isListed = offer.bool("listed"),
          brand = brand(offer.obj("brand")),
        ),
    )
  }

  /** The detail is the offer itself with the user's coupon codes from it. */
  fun offerDetail(json: JsonObject, feed: FeedLoad?, log: Log): OfferDetail =
    OfferDetail(
      offer = offer(json, feed, log),
      couponCodes =
        json.array("couponCodes").readable("an offer's coupon codes", log, ::couponCode),
    )

  /** The reason a reveal's problem stands for, or `null` for a problem that is an error. */
  fun unavailableReason(problem: Problem): RevealUnavailableReason? =
    if (problem.status != 409) null
    else
      when (problem.code) {
        "sold-out" -> RevealUnavailableReason.SoldOut
        "quota-reached" -> RevealUnavailableReason.QuotaReached
        "not-available" -> RevealUnavailableReason.NotAvailable
        else -> RevealUnavailableReason.Other
      }

  fun revealCoupon(couponId: String, feedId: String?): String = buildJsonObject {
    put("couponId", couponId)
    if (feedId != null) put("feedId", feedId)
  }
    .toString()

  fun consent(analytics: Boolean, personalisation: Boolean): String = buildJsonObject {
    put("analytics", analytics)
    put("personalisation", personalisation)
  }
    .toString()

  fun sendEvents(sentAt: Instant, events: List<ClientEvent>): String = buildJsonObject {
    put("sentAt", IsoDate.format(sentAt))
    putJsonArray("events") {
      for (event in events) {
        add(
          buildJsonObject {
            put("id", event.id)
            put("name", event.name)
            put("occurredAt", IsoDate.format(event.occurredAt))
            putJsonObject("properties") { for ((key, value) in event.properties) put(key, value) }
          },
        )
      }
    }
  }
    .toString()
}

/** An event for `POST /v1/me/events`. */
internal data class ClientEvent(
  val id: String,
  val name: String,
  val occurredAt: Instant,
  val properties: Map<String, String>,
)

/**
 * One list item read, or why this SDK version cannot read it: one unreadable item does not fail its
 * page.
 */
internal fun <Item> JsonArray.readable(
  list: String,
  log: Log,
  read: (JsonObject) -> Item?,
): List<Item> = mapNotNull { element ->
  try {
    read(JsonRead.obj(element, "an item"))
  } catch (e: WireException) {
    log.error { "Skipped an item of $list this SDK version cannot read: ${e.message}" }
    null
  }
}

/** A problem's fields, from its JSON body; anything unreadable is left out. */
internal fun problemFields(body: String): JsonObject? =
  try {
    JsonRead.parse(body) as? JsonObject
  } catch (e: WireException) {
    null
  }

internal fun JsonObject.lenientString(key: String): String? =
  (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement.asObject(at: String): JsonObject = JsonRead.obj(this, at)
