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
internal class PreviewServer(
  private val reveal: VeraHubPreview.RevealBehaviour,
  private val latency: Duration,
  now: Instant,
) : Transport {
  private val lock = Any()

  /** The user's holding entries, newest first, as the holdings list carries them. */
  private val holdings: MutableList<JsonObject> =
    fixture("responses/listHoldings.200")["items"]!!
      .jsonArray
      .map { withPreviewCode(it.jsonObject) }
      .toMutableList()
  private val views = mutableListOf<VeraHubPreview.SentView>()

  /**
   * When a held benefit with a cooldown gives a new code: a month after the preview started, so it
   * is always ahead, as a deployment shows it only while the cooldown runs.
   */
  private val nextRevealAt = format.format(now.plusSeconds(30L * 24 * 3600))

  val sentViews: List<VeraHubPreview.SentView>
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
    val (status, answer) = synchronized(lock) { route(request.method, path, query, body) }
    val headers =
      mutableMapOf(
        "Content-Type" to if (status < 400) "application/json" else "application/problem+json",
        "X-Request-Id" to "preview-${UUID.randomUUID().toString().take(8)}",
      )
    if (status == 429 && reveal is VeraHubPreview.RevealBehaviour.RateLimited) {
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
    // `offers/<offerId>` and `benefits/<benefitId>/reveal` match as `offers/*` and so on.
    val id = path.getOrElse(1) { "" }
    val route =
      "$method " +
        (if (path.size > 1) listOf(path[0], "*") + path.drop(2) else path).joinToString("/")
    return when (route) {
      "GET offers" -> {
        val list = fixture("responses/listOffers.200")
        var items = list["items"]!!.jsonArray.map { it.jsonObject }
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
        val detail = fixture("responses/getOffer.200")
        if (detail["offer"]!!.jsonObject["id"]?.jsonPrimitive?.content != id)
          return problem("offer-not-found")
        val user =
          detail["user"]!!
            .jsonObject
            .with(
              "benefits" to JsonArray(benefitStates()),
              "holdings" to
                JsonArray(holdings.filter { it.holding["offerId"]?.jsonPrimitive?.content == id }),
            )
        200 to detail.with("user" to user)
      }
      "GET categories" -> 200 to fixture("responses/listCategories.200")
      "GET holdings" -> {
        val page =
          SamplePages.page(
            holdings.toList(),
            "holdings",
            { it.holding["id"]?.jsonPrimitive?.content },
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
      "POST benefits/*/reveal" -> revealBenefit(id)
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
          views += VeraHubPreview.SentView(offerId, feedId, occurredAt)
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

  private fun revealBenefit(benefitId: String): Pair<Int, JsonObject?> {
    val offer = fixture("responses/getOffer.200")["offer"]!!.jsonObject
    val state = benefitStates().firstOrNull { it["benefitId"]?.jsonPrimitive?.content == benefitId }
    if (state == null) return problem("benefit-not-found")
    when (reveal) {
      is VeraHubPreview.RevealBehaviour.Unavailable ->
        return problem(
          when (reveal.reason) {
            RevealUnavailableReason.SoldOut -> "sold-out"
            RevealUnavailableReason.QuotaReached -> "quota-reached"
            is RevealUnavailableReason.LimitReached -> "user-limit-reached"
            else -> "not-available"
          },
        )
      is VeraHubPreview.RevealBehaviour.RateLimited -> return problem("rate-limited")
      VeraHubPreview.RevealBehaviour.Succeed -> {}
    }
    val held = holdings.firstOrNull { it.holding["benefitId"]?.jsonPrimitive?.content == benefitId }
    if (held != null) {
      // As the API answers: a held code with a new one still to come is a cooldown; one without
      // is the user's for good. The sample's `nextRevealAt` is taken as ahead.
      val next = state["nextRevealAt"]
      return 200 to
        if (next != null) {
          JsonObject(
            mapOf(
              "outcome" to JsonPrimitive("cooldown"),
              "holding" to held.holding,
              "nextRevealAt" to next,
            ),
          )
        } else {
          JsonObject(mapOf("outcome" to JsonPrimitive("already-held"), "holding" to held.holding))
        }
    }
    val sample = fixture("responses/revealBenefit.200")
    val holding =
      sample["holding"]!!
        .jsonObject
        .with(
          "id" to JsonPrimitive(UUID.randomUUID().toString()),
          "benefitId" to JsonPrimitive(benefitId),
          "offerId" to offer["id"],
          "heldAt" to JsonPrimitive(format.format(Instant.now())),
          "clickOut" to state["clickOut"],
        )
    // The sample's coupon the user does not hold has no cooldown: its new code is theirs for good.
    val answer =
      withPreviewCode(
        sample.with(
          "holding" to holding,
          "outcome" to JsonPrimitive("allocated"),
          "nextRevealAt" to null,
        ),
      )
    val benefit =
      offer["benefits"]!!
        .jsonArray
        .map { it.jsonObject }
        .firstOrNull { it["id"]?.jsonPrimitive?.content == benefitId }
    val heldBenefit =
      JsonObject(
        buildMap {
          put("valueText", benefit?.get("valueText") ?: JsonPrimitive(""))
          put("title", benefit?.get("title") ?: JsonPrimitive(""))
          benefit?.get("conditions")?.let { put("conditions", it) }
        },
      )
    val entry =
      JsonObject(
        mapOf(
          "holding" to answer.holding,
          "benefit" to heldBenefit,
          "offer" to
            JsonObject(
              mapOf(
                "id" to offer["id"]!!,
                "listed" to JsonPrimitive(true),
                "brand" to offer["brand"]!!,
              ),
            ),
        ),
      )
    holdings.add(0, entry)
    return 200 to answer
  }

  /**
   * The user's state of each benefit of the sample offer, its cooldown ending at [nextRevealAt].
   */
  private fun benefitStates(): List<JsonObject> =
    fixture("responses/getOffer.200")["user"]!!.jsonObject["benefits"]!!.jsonArray.map { element ->
      val state = element.jsonObject
      if (state["nextRevealAt"] != null) state.with("nextRevealAt" to JsonPrimitive(nextRevealAt))
      else state
    }

  private companion object {
    val format: DateTimeFormatter =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        .withZone(ZoneOffset.UTC)

    val JsonObject.holding: JsonObject
      get() = this["holding"]!!.jsonObject

    fun fixture(name: String): JsonObject =
      Json.parseToJsonElement(fixtures.getValue(name)).jsonObject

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

    /** [entry] with the coupon code of its `holding` replaced by a visibly fake one. */
    fun withPreviewCode(entry: JsonObject): JsonObject {
      val holding = entry.holding
      val coupon = holding["coupon"] as? JsonObject ?: return entry
      val letters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
      val code = "PREVIEW-" + (1..4).map { letters.random() }.joinToString("")
      return entry.with(
        "holding" to holding.with("coupon" to coupon.with("code" to JsonPrimitive(code))),
      )
    }

    fun decode(text: String): String = java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
  }
}
