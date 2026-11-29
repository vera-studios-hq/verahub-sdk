package io.verahub.sdk.internal

import io.verahub.sdk.Benefit
import io.verahub.sdk.BenefitForUser
import io.verahub.sdk.BenefitKind
import io.verahub.sdk.Brand
import io.verahub.sdk.CategorySummary
import io.verahub.sdk.ClickOut
import io.verahub.sdk.FeedLoad
import io.verahub.sdk.HeldBenefit
import io.verahub.sdk.HeldOffer
import io.verahub.sdk.Holding
import io.verahub.sdk.HoldingCoupon
import io.verahub.sdk.HoldingEntry
import io.verahub.sdk.Offer
import io.verahub.sdk.OfferCategory
import io.verahub.sdk.OfferDetail
import io.verahub.sdk.OfferImages
import io.verahub.sdk.RemoteImage
import io.verahub.sdk.RevealResult
import io.verahub.sdk.RevealUnavailableReason
import io.verahub.sdk.VeraHubException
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

  /** `null` for a kind this SDK version cannot show. */
  private fun benefit(json: JsonObject): Benefit? {
    val kind = BenefitKind(json.string("kind"))
    val benefit =
      Benefit(
        id = json.string("id"),
        kind = kind,
        valueText = json.string("valueText"),
        title = json.string("title"),
        conditions = json.stringOrNull("conditions"),
        endsAt = json.instantOrNull("endsAt"),
      )
    return benefit.takeIf { kind in BenefitKind.supported }
  }

  fun offer(json: JsonObject, feed: FeedLoad?): Offer {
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
      benefits = json.array("benefits").mapNotNull { benefit(JsonRead.obj(it, "a benefit")) },
      feed = feed,
    )
  }

  fun category(json: JsonObject): CategorySummary =
    CategorySummary(
      key = json.string("key"),
      name = json.string("name"),
      offerCount = json.int("offerCount"),
    )

  private fun clickOut(json: JsonObject?): ClickOut? = json?.let { ClickOut(url = it.url("url")) }

  /** `null` for a kind this SDK version cannot show. */
  fun holding(json: JsonObject): Holding? {
    val kind = BenefitKind(json.string("kind"))
    val holding =
      Holding(
        id = json.string("id"),
        kind = kind,
        benefitId = json.string("benefitId"),
        offerId = json.string("offerId"),
        heldAt = json.instant("heldAt"),
        expiresAt = json.instantOrNull("expiresAt"),
        isExpired = json.bool("expired"),
        clickOut = clickOut(json.objOrNull("clickOut")),
        coupon = json.objOrNull("coupon")?.let { HoldingCoupon(code = it.string("code")) },
      )
    return holding.takeIf { kind in BenefitKind.supported }
  }

  /** `null` for a holding of a kind this SDK version cannot show. */
  fun holdingEntry(json: JsonObject): HoldingEntry? {
    val holding = holding(json.obj("holding"))
    val benefit = json.obj("benefit")
    val offer = json.obj("offer")
    val heldBenefit =
      HeldBenefit(
        valueText = benefit.string("valueText"),
        title = benefit.string("title"),
        conditions = benefit.stringOrNull("conditions"),
      )
    val heldOffer =
      HeldOffer(
        id = offer.string("id"),
        isListed = offer.bool("listed"),
        brand = brand(offer.obj("brand")),
      )
    return holding?.let { HoldingEntry(holding = it, benefit = heldBenefit, offer = heldOffer) }
  }

  fun offerDetail(json: JsonObject, feed: FeedLoad?): OfferDetail {
    val offer = offer(json.obj("offer"), feed)
    val user = json.obj("user")
    val shown = offer.benefits.map { it.id }.toSet()
    return OfferDetail(
      offer = offer,
      benefits =
        user
          .array("benefits")
          .map { JsonRead.obj(it, "a benefit for the user") }
          .filter { it.string("benefitId") in shown }
          .map {
            BenefitForUser(
              benefitId = it.string("benefitId"),
              nextRevealAt = it.instantOrNull("nextRevealAt"),
              clickOut = clickOut(it.objOrNull("clickOut")),
            )
          },
      holdings = user.array("holdings").mapNotNull { holdingEntry(JsonRead.obj(it, "a holding")) },
    )
  }

  fun revealResult(json: JsonObject): RevealResult {
    val wireHolding = json.obj("holding")
    val nextRevealAt = json.instantOrNull("nextRevealAt")
    val outcome = json.string("outcome")
    val holding =
      holding(wireHolding)
        ?: throw VeraHubException(
          VeraHubException.Kind.UNEXPECTED,
          "VeraHub revealed a ${wireHolding.string("kind")} holding, which this SDK version cannot show.",
        )
    return when (outcome) {
      "already-held" -> RevealResult.AlreadyHeld(holding, nextRevealAt)
      "cooldown" ->
        if (nextRevealAt != null) RevealResult.Cooldown(holding, nextRevealAt)
        else RevealResult.AlreadyHeld(holding, null)
      // `allocated`, and an outcome this version does not know, which the spec says is a success.
      else -> RevealResult.Revealed(holding, nextRevealAt)
    }
  }

  /** The reason a reveal's problem stands for, or `null` for a problem that is an error. */
  fun unavailableReason(problem: Problem): RevealUnavailableReason? =
    when (problem.code) {
      "sold-out" -> RevealUnavailableReason.SoldOut
      "quota-reached" -> RevealUnavailableReason.QuotaReached
      "not-available" -> RevealUnavailableReason.NotAvailable
      "user-limit-reached" -> RevealUnavailableReason.LimitReached(problem.nextRevealAt)
      else -> if (problem.status == 409) RevealUnavailableReason.Other else null
    }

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
