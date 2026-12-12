package io.verahub.sdk.preview

import io.verahub.sdk.RevealUnavailableReason
import io.verahub.sdk.internal.HttpRequest
import io.verahub.sdk.internal.HttpResponse
import io.verahub.sdk.internal.Transport
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlin.time.Duration
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Answers the client's requests as the publisher API would, from the fixtures, and keeps what the
 * user reveals in memory.
 */
internal class PreviewTransport(
  private val reveal: VeraHubPreviewServer.RevealBehaviour,
  private val latency: Duration,
  now: Instant,
) : Transport {
  private val lock = Any()

  /**
   * When a coupon with a waiting period gives a new code: a month after the preview started, so it
   * is always ahead, as a deployment shows it only while the user waits.
   */
  private val nextRevealAt = format.format(now.plusSeconds(30L * 24 * 3600))

  /**
   * When a sample coupon ends and a sample code expires: a year after the preview started, so the
   * sample never shows an ended coupon or an expired code that says it is not expired.
   */
  private val later = format.format(now.plusSeconds(365L * 24 * 3600))

  /** The user's coupon codes, newest first, as the coupon-code list carries them. */
  private val couponCodes: MutableList<JsonObject> =
    fixture("responses/getOffer.200")["couponCodes"]!!
      .jsonArray
      .map { code ->
        val held = code.jsonObject
        withPreviewCode(
          held.with(
            "coupon" to shifted(held["coupon"]!!.jsonObject),
            "expiresAt" to held["expiresAt"]?.let { JsonPrimitive(later) },
          ),
        )
      }
      .toMutableList()
  private val views = mutableListOf<VeraHubPreviewServer.SentView>()

  val sentViews: List<VeraHubPreviewServer.SentView>
    get() = synchronized(lock) { views.toList() }

  override suspend fun send(request: HttpRequest): HttpResponse {
    if (latency.isPositive()) delay(latency.inWholeMilliseconds)
    val uri = URI(request.url)
    val path = uri.path.split("/").filter { it.isNotEmpty() }.drop(2)
    val query =
      uri.rawQuery?.split("&")?.map { pair ->
        val parts = pair.split("=", limit = 2)
        decode(parts[0]) to decode(parts.getOrElse(1) { "" })
      } ?: emptyList()
    val body =
      request.body?.let {
        runCatching { Json.parseToJsonElement(it.toString(Charsets.UTF_8)) as? JsonObject }
          .getOrNull()
      }
    val (status, answer) =
    // Every request with a user token states the kinds the app shows; the API refuses one that
    // does not.
    if (request.headers["VeraHub-Benefit-Kinds"].isNullOrBlank()) problem("request-invalid")
      else synchronized(lock) { route(request.method, path, query, body) }
    val headers =
      mutableMapOf(
        "Content-Type" to if (status < 400) "application/json" else "application/problem+json",
        "X-Request-Id" to "preview-${UUID.randomUUID().toString().take(8)}",
      )
    if (status == 429 && reveal is VeraHubPreviewServer.RevealBehaviour.RateLimited) {
      // As a deployment sends it: whole seconds, at least 1; at most the day the client takes.
      val seconds = reveal.retryAfter.inWholeMilliseconds / 1000.0
      headers["Retry-After"] = ceil(seconds.coerceIn(1.0, 86_400.0)).toLong().toString()
    }
    return HttpResponse(status, headers, answer?.toString()?.toByteArray() ?: ByteArray(0))
  }

  /** The answer to `method /v1/me/<path>`; called with the lock held. */
  private fun route(
    method: String,
    path: List<String>,
    query: List<Pair<String, String>>,
    body: JsonObject?,
  ): Pair<Int, JsonObject?> {
    // `offers/<offerId>` and `coupon-codes/<couponCodeId>` match as `offers/*` and so on.
    val id = path.getOrElse(1) { "" }
    val route =
      "$method " +
        (if (path.size > 1) listOf(path[0], "*") + path.drop(2) else path).joinToString("/")
    return when (route) {
      "GET offers" -> {
        val list = fixture("responses/listOffers.200")
        var items = list["items"]!!.jsonArray.map { withShiftedCoupons(it.jsonObject) }
        val category = query.firstOrNull { it.first == "category" }?.second
        if (category != null) {
          items = items.filter { offer ->
            offer["categories"]!!.jsonArray.any {
              it.jsonObject["key"]?.jsonPrimitive?.content == category
            }
          }
        }
        // A list's later pages keep the feed load of its first, as the API's do.
        val feedId = SamplePages.list(query) ?: UUID.randomUUID().toString()
        val page =
          SamplePages.page(items, feedId, { it["id"]?.jsonPrimitive?.content }, query)
            ?: return problem("cursor-invalid")
        200 to
          list.with(
            "items" to JsonArray(page.first),
            "feedId" to JsonPrimitive(feedId),
            "nextCursor" to page.second?.let { JsonPrimitive(it) },
          )
      }
      "GET offers/*" -> {
        val detail = withShiftedCoupons(fixture("responses/getOffer.200"))
        if (detail["id"]?.jsonPrimitive?.content != id) return problem("offer-not-found")
        200 to detail.with("couponCodes" to JsonArray(couponCodes.filter { it.offerId == id }))
      }
      "GET categories" -> 200 to fixture("responses/listCategories.200")
      "GET coupon-codes" -> {
        val page =
          SamplePages.page(
            couponCodes.toList(),
            "coupon-codes",
            { it["id"]?.jsonPrimitive?.content },
            query,
          ) ?: return problem("cursor-invalid")
        200 to
          JsonObject(
            buildMap {
              put("items", JsonArray(page.first))
              page.second?.let { put("nextCursor", JsonPrimitive(it)) }
            },
          )
      }
      "GET coupon-codes/*" ->
        couponCodes.firstOrNull { it["id"]?.jsonPrimitive?.content == id }?.let { 200 to it }
          ?: problem("coupon-code-not-found")
      "POST coupon-codes" -> {
        val couponId =
          (body?.get("couponId") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return problem("request-invalid")
        revealCoupon(couponId)
      }
      "PUT consent" -> {
        val analytics = (body?.get("analytics") as? JsonPrimitive)?.booleanOrNull
        val personalisation = (body?.get("personalisation") as? JsonPrimitive)?.booleanOrNull
        if (analytics == null || personalisation == null) return problem("request-invalid")
        200 to
          JsonObject(
            mapOf(
              "analytics" to JsonPrimitive(analytics),
              "personalisation" to JsonPrimitive(personalisation),
              "updatedAt" to JsonPrimitive(format.format(Instant.now())),
            ),
          )
      }
      "POST events" -> {
        for (event in
          (body?.get("events") as? JsonArray ?: JsonArray(emptyList())).mapNotNull {
            it as? JsonObject
          }) {
          if (event["name"]?.jsonPrimitive?.content != "offerViewed") continue
          val properties = event["properties"] as? JsonObject ?: continue
          val offerId = properties["offerId"]?.jsonPrimitive?.content ?: continue
          val feedId = properties["feedId"]?.jsonPrimitive?.content ?: continue
          val occurredAt =
            event["occurredAt"]?.jsonPrimitive?.content?.let {
              runCatching { Instant.parse(it) }.getOrNull()
            } ?: Instant.now()
          views += VeraHubPreviewServer.SentView(offerId, feedId, occurredAt)
        }
        204 to null
      }
      else ->
        404 to
          JsonObject(
            mapOf(
              "type" to JsonPrimitive("about:blank"),
              "title" to JsonPrimitive("Not Found"),
              "status" to JsonPrimitive(404),
            ),
          )
    }
  }

  private fun revealCoupon(couponId: String): Pair<Int, JsonObject?> {
    val offer = withShiftedCoupons(fixture("responses/getOffer.200"))
    val coupon =
      offer["coupons"]!!
        .jsonArray
        .map { it.jsonObject }
        .firstOrNull { it["id"]?.jsonPrimitive?.content == couponId }
        ?: return problem("coupon-not-found")
    // The reveal limit counts before anything else, as on a deployment.
    if (reveal is VeraHubPreviewServer.RevealBehaviour.RateLimited) return problem("rate-limited")
    // As the API answers: a code the user holds blocks a new one, held for good or the latest while
    // they wait for a new one (the sample's waiting period is taken as running), whatever has
    // happened to the coupon since.
    couponCodes
      .firstOrNull { it["coupon"]!!.jsonObject["id"]?.jsonPrimitive?.content == couponId }
      ?.let {
        return 200 to it
      }
    when (reveal) {
      is VeraHubPreviewServer.RevealBehaviour.Unavailable ->
        return when (reveal.reason) {
          RevealUnavailableReason.SoldOut -> problem("sold-out")
          RevealUnavailableReason.QuotaReached -> problem("quota-reached")
          RevealUnavailableReason.NotAvailable -> problem("not-available")
          // A conflict this SDK version does not know, as a later API version could answer.
          else -> 409 to unknownConflict
        }
      is VeraHubPreviewServer.RevealBehaviour.RateLimited,
      VeraHubPreviewServer.RevealBehaviour.Succeed -> {}
    }
    // The sample's coupon the user does not hold has no waiting period: its new code is theirs for
    // good.
    val code =
      withPreviewCode(
        JsonObject(
          mapOf(
            "id" to JsonPrimitive(UUID.randomUUID().toString()),
            "code" to JsonPrimitive(""),
            "revealedAt" to JsonPrimitive(format.format(Instant.now())),
            "expiresAt" to JsonPrimitive(later),
            "expired" to JsonPrimitive(false),
            "clickOut" to coupon["clickOut"]!!,
            "coupon" to coupon.with("clickOut" to null, "nextRevealAt" to null),
            "offer" to
              JsonObject(
                mapOf(
                  "id" to offer["id"]!!,
                  "listed" to JsonPrimitive(true),
                  "brand" to offer["brand"]!!,
                ),
              ),
          ),
        ),
      )
    couponCodes.add(0, code)
    return 201 to code
  }

  /** [offer] with each coupon's waiting period ending at [nextRevealAt]. */
  private fun withShiftedCoupons(offer: JsonObject): JsonObject =
    offer.with("coupons" to JsonArray(offer["coupons"]!!.jsonArray.map { shifted(it.jsonObject) }))

  /** [coupon] with its waiting period, if it has one, ending at [nextRevealAt]. */
  private fun shifted(coupon: JsonObject): JsonObject =
    coupon.with(
      "nextRevealAt" to coupon["nextRevealAt"]?.let { JsonPrimitive(nextRevealAt) },
      "endsAt" to coupon["endsAt"]?.let { JsonPrimitive(later) },
    )

  private companion object {
    val format: DateTimeFormatter =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        .withZone(ZoneOffset.UTC)

    /** A coupon code's offer id. */
    val JsonObject.offerId: String?
      get() = this["offer"]!!.jsonObject["id"]?.jsonPrimitive?.content

    fun fixture(name: String): JsonObject =
      Json.parseToJsonElement(fixtures.getValue(name)).jsonObject

    /** A refusal of a reveal with a code no SDK version knows yet. */
    val unknownConflict =
      JsonObject(
        mapOf(
          "type" to JsonPrimitive("/problems/preview-conflict"),
          "code" to JsonPrimitive("preview-conflict"),
          "title" to JsonPrimitive("Conflict"),
          "status" to JsonPrimitive(409),
          "detail" to
            JsonPrimitive("The preview answers a refusal this SDK version does not know."),
        ),
      )

    fun problem(code: String): Pair<Int, JsonObject> {
      val problem = fixture("problems/$code")
      return problem["status"]!!.jsonPrimitive.intOrNull!! to problem
    }

    fun JsonObject.with(vararg changes: Pair<String, JsonElement?>): JsonObject =
      JsonObject(
        toMutableMap().apply {
          for ((key, value) in changes) if (value == null) remove(key) else put(key, value)
        },
      )

    /** [couponCode] with its code replaced by a visibly fake one. */
    fun withPreviewCode(couponCode: JsonObject): JsonObject {
      val letters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
      val code = "PREVIEW-" + (1..4).map { letters.random() }.joinToString("")
      return couponCode.with("code" to JsonPrimitive(code))
    }

    fun decode(text: String): String = java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
  }
}
