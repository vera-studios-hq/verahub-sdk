package io.verahub.sdk

import io.verahub.sdk.internal.ClientContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class CatalogueTest : ApiTest() {
  @Test
  fun offersReadTheListFixture() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
    val client = makeClient(api)
    val offers = client.offers().loadNext()

    val offer = offers.first()
    assertEquals(1, offers.size)
    assertEquals("019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70", offer.id)
    assertEquals("Alpenwerk", offer.brand.name)
    assertEquals("https://media.verahub.io/i/4f7c1e9a2b6d8f03.webp", offer.brand.logo.url)
    assertEquals(768, offer.brand.logoWide?.width)
    assertEquals("Für die ganze Familie", offer.subline)
    assertEquals(1440, offer.images.tall.height)
    assertEquals(listOf("sports-outdoors", "fashion"), offer.categories.map { it.key })
    assertEquals(listOf("25 %", "10 %"), offer.benefits.map { it.valueText })
    assertEquals(BenefitKind.COUPON, offer.benefits[0].kind)
    assertEquals(date("2027-03-31T21:59:59.000Z"), offer.benefits[0].endsAt)
    assertNull(offer.benefits[1].conditions)
    assertEquals("AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc", offer.feedId)
    client.signOut()
  }

  @Test
  fun offerDetailReadsTheDetailFixtureAndKeepsTheFeedLoad() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
    api.on(
      "GET",
      "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70",
      Answer.ok("responses/getOffer.200"),
    )
    val client = makeClient(api)
    val offer = client.offers().loadNext().first()

    val detail = client.offerDetail(offer)

    assertEquals("25 % auf Wanderschuhe", detail.offer.title)
    assertEquals(offer.feedId, detail.offer.feedId)
    // The detail names the feed load it was opened from, so opens trace back to the list.
    assertEquals(
      listOf("AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc"),
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0].query["feedId"],
    )
    val first = detail.user(detail.offer.benefits[0])!!
    assertEquals(date("2026-12-23T09:30:00.000Z"), first.nextRevealAt)
    assertEquals("https://go.verahub.de/c/Z_5x3itlMvapTalKrIRGLVRHZb_y2YHV", first.clickOut?.url)
    assertNull(detail.user(detail.offer.benefits[1])?.nextRevealAt)
    val held = detail.holdings.first()
    assertEquals("ALPEN-7K4Q-92XD", held.holding.coupon?.code)
    assertTrue(held.offer.isListed)
    client.signOut()
  }

  @Test
  fun offerDetailByIdHasNoFeedLoad() = runClientTest {
    val api = FakeApi()
    api.on(
      "GET",
      "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70",
      Answer.ok("responses/getOffer.200"),
    )
    val client = makeClient(api)
    val detail = client.offerDetail("019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")
    assertNull(detail.offer.feedId)
    assertNull(
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0].query["feedId"],
    )
    client.signOut()
  }

  @Test
  fun offerDetailByIdAndFeedIdNamesThatFeedLoad() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
    api.on(
      "GET",
      "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70",
      Answer.ok("responses/getOffer.200"),
    )
    val client = makeClient(api)
    val listed = client.offers().loadNext().first()
    // The app keeps only plain values between its list and its detail screen.
    val (offerId, feedId) = listed.id to listed.feedId

    val detail = client.offerDetail(offerId, feedId)

    assertEquals("AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc", detail.offer.feedId)
    assertEquals(
      listOf("AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc"),
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0].query["feedId"],
    )
    // The same offer as opened from the list itself.
    assertEquals(client.offerDetail(listed).offer, detail.offer)
    assertEquals(client.offerDetail(listed).offer.hashCode(), detail.offer.hashCode())
    client.signOut()
  }

  @Test
  fun offerDetailLeavesOutAnEmptyOrOverlongFeedId() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers/o-1", Answer.ok("responses/getOffer.200"))
    val client = makeClient(api)
    // VeraHub takes up to 64 code points: 40 "é" written as e and a combining accent are 80.
    val leftOut = listOf(null, "", "a".repeat(65), "ä".repeat(65), "e\u0301".repeat(40))
    for (feedId in leftOut) assertNull(client.offerDetail("o-1", feedId).offer.feedId)
    val sent = listOf("a".repeat(64), "😀".repeat(64))
    for (feedId in sent) assertEquals(feedId, client.offerDetail("o-1", feedId).offer.feedId)
    assertEquals(
      leftOut.map { null } + sent.map { listOf(it) },
      api.received("GET", "/v1/me/offers/o-1").map { it.query["feedId"] },
    )
    client.signOut()
  }

  @Test
  fun categoriesReadTheCategoryFixture() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories", Answer.ok("responses/listCategories.200"))
    val client = makeClient(api)
    val categories = client.categories()
    assertEquals(CategorySummary("fashion", "Mode & Accessoires", 12), categories.first())
    assertEquals(
      fixtureObject("responses/listCategories.200")["items"]!!.jsonArray.size,
      categories.size,
    )
    client.signOut()
  }

  @Test
  fun holdingsReadTheHoldingsFixture() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/holdings", Answer.okJson(lastPage("responses/listHoldings.200")))
    val client = makeClient(api)
    val entry = client.holdings().loadNext().first()
    assertEquals("ALPEN-7K4Q-92XD", entry.holding.coupon?.code)
    assertEquals(date("2026-11-23T09:30:00.000Z"), entry.holding.heldAt)
    assertFalse(entry.holding.isExpired)
    assertEquals("25 % auf Wanderschuhe", entry.benefit.title)
    assertEquals("Alpenwerk", entry.offer.brand.name)
    client.signOut()
  }

  @Test
  fun everyRequestNamesTheUserTheSdkAndTheBenefitKinds() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
    api.on("GET", "/v1/me/categories", Answer.ok("responses/listCategories.200"))
    api.on("GET", "/v1/me/holdings", Answer.okJson(lastPage("responses/listHoldings.200")))
    api.on("GET", "/v1/me/offers/o-1", Answer.ok("responses/getOffer.200"))
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.ok("responses/revealBenefit.200"))
    val client = makeClient(api, userId = "u-48151623", token = TokenCallback("t-a"))

    client.offers(category = "fashion").loadNext()
    client.categories()
    client.holdings().loadNext()
    client.offerDetail("o-1")
    client.reveal("b-1")

    val calls = api.received.filter { it.path != "/v1/me/consent" }
    assertEquals(5, calls.size)
    for (call in calls) {
      assertEquals("Bearer t-a", call.header("Authorization"))
      assertEquals("u-48151623", call.header("VeraHub-Expected-User"))
      val header = call.header("VeraHub-Client")!!
      assertTrue(
        headerNames(header).all {
          it in setOf("sdk", "os", "app", "build", "device", "locale", "tz")
        },
        header,
      )
      assertTrue(header.startsWith("sdk=\"android/${VeraHubClient.SDK_VERSION}\", os=\""), header)
    }
    for (call in calls.filter { it.method == "GET" }) assertEquals(
      listOf("coupon"),
      call.query["benefitKinds"],
    )
    assertEquals(listOf("fashion"), api.received("GET", "/v1/me/offers")[0].query["category"])
    assertTrue(api.received("POST", "/v1/me/benefits/b-1/reveal")[0].query.isEmpty())
    client.signOut()
  }

  /**
   * The member names of an RFC 9651 dictionary of strings; commas inside a quoted value (a device
   * such as `Mac14,2`) do not separate members.
   */
  private fun headerNames(header: String): List<String> {
    val names = mutableListOf<String>()
    var member = StringBuilder()
    var quoted = false
    var escaped = false
    for (character in "$header,") {
      if (character == ',' && !quoted) {
        names += member.toString().split("=", limit = 2)[0].trim()
        member = StringBuilder()
        continue
      }
      member.append(character)
      if (escaped) escaped = false
      else if (quoted && character == '\\') escaped = true
      else if (character == '"') quoted = !quoted
    }
    return names
  }

  @Test
  fun theSdkNamesTheVersionItIsPublishedAs() {
    assertEquals(System.getProperty("verahub.version"), VeraHubClient.SDK_VERSION)
  }

  @Test
  fun clientHeaderValuesAreAsciiStringsOfAtMost128Characters() {
    assertEquals("\"Z?rich \\\"x\\\" \\\\\"", ClientContext.quoted("Zürich \"x\" \\"))
    assertEquals(130, ClientContext.quoted("a".repeat(200)).length)
    // A character outside the BMP is one character, replaced once.
    assertEquals("\"a?b\"", ClientContext.quoted("a😀b"))
    val header =
      ClientContext(
          os = "android/15",
          app = null,
          build = "",
          device = "Pixel, 9",
          locale = { "de-DE" },
          timeZone = { null },
        )
        .header()
    assertEquals(
      "sdk=\"android/${VeraHubClient.SDK_VERSION}\", os=\"android/15\", device=\"Pixel, 9\", locale=\"de-DE\"",
      header,
    )
  }

  @Test
  fun pagingFollowsTheCursorAndKeepsTheFirstPagesFeedLoad() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers") { request ->
      if (request.query["cursor"] == null)
        Answer.okJson(page(listOf("o-1", "o-2"), feedId = "feed-a", next = "c-2"))
      else Answer.okJson(page(listOf("o-3"), feedId = "feed-b", next = null))
    }
    val client = makeClient(api)
    val offers = client.offers()

    val first = offers.loadNext()
    assertFalse(offers.isComplete)
    val second = offers.loadNext()
    val third = offers.loadNext()

    assertEquals(listOf("o-1", "o-2"), first.map { it.id })
    assertEquals(listOf("o-3"), second.map { it.id })
    assertTrue(third.isEmpty())
    assertTrue(offers.isComplete)
    assertEquals(listOf("o-1", "o-2", "o-3"), offers.items.map { it.id })
    assertEquals(setOf<String?>("feed-a"), (first + second).map { it.feedId }.toSet())
    assertEquals(
      listOf(emptyList(), listOf("c-2")),
      api.received("GET", "/v1/me/offers").map { it.query["cursor"] ?: emptyList() },
    )
    client.signOut()
  }

  @Test
  fun everyPageOfAListAsksForTheChosenPageSize() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers") { request ->
      if (request.query["cursor"] == null)
        Answer.okJson(page(listOf("o-1", "o-2"), feedId = "feed-a", next = "c-2"))
      else Answer.okJson(page(listOf("o-3"), feedId = "feed-a", next = null))
    }
    api.on("GET", "/v1/me/holdings") { request ->
      val list = fixtureObject("responses/listHoldings.200")
      Answer.okJson(
        list
          .with("nextCursor" to if (request.query["cursor"] == null) JsonPrimitive("h-2") else null)
          .toString(),
      )
    }
    val client = makeClient(api)

    val offers = client.offers(category = "fashion", pageSize = 2)
    offers.loadNext()
    offers.loadNext()
    val holdings = client.holdings(pageSize = 3)
    holdings.loadNext()
    holdings.loadNext()

    assertEquals(
      listOf(listOf("2"), listOf("2")),
      api.received("GET", "/v1/me/offers").map { it.query["limit"] },
    )
    assertEquals(
      listOf(listOf("3"), listOf("3")),
      api.received("GET", "/v1/me/holdings").map { it.query["limit"] },
    )
  }

  @Test
  fun withoutAPageSizeNoLimitIsSent() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
    api.on("GET", "/v1/me/holdings", Answer.okJson(lastPage("responses/listHoldings.200")))
    val client = makeClient(api)

    client.offers().loadNext()
    client.holdings().loadNext()

    assertTrue(api.received.filter { it.method == "GET" }.all { it.query["limit"] == null })
  }

  @Test
  fun aPageSizeOutsideTheApisRangeIsKeptInIt() = runClientTest {
    for ((pageSize, limit) in listOf(0 to "1", -3 to "1", 101 to "100", Int.MAX_VALUE to "100")) {
      val api = FakeApi()
      api.on("GET", "/v1/me/offers", Answer.okJson(lastPage("responses/listOffers.200")))
      api.on("GET", "/v1/me/holdings", Answer.okJson(lastPage("responses/listHoldings.200")))
      val client = makeClient(api)

      client.offers(pageSize = pageSize).loadNext()
      client.holdings(pageSize = pageSize).loadNext()

      assertEquals(
        listOf(listOf(limit), listOf(limit)),
        api.received.filter { it.method == "GET" }.map { it.query["limit"] },
        "$pageSize",
      )
    }
  }

  @Test
  fun concurrentPageLoadsReturnEachPageOnce() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/offers") { request ->
      val index = request.query["cursor"]?.first()?.drop(2)?.toInt() ?: 1
      Answer.okJson(
        page(listOf("o-$index"), feedId = "f", next = if (index < 3) "c-${index + 1}" else null),
      )
    }
    val client = makeClient(api)
    val offers = client.offers()

    val pages = (1..3).map { async { offers.loadNext() } }.awaitAll()

    assertEquals(listOf("o-1", "o-2", "o-3"), pages.flatten().map { it.id }.sorted())
    client.signOut()
  }

  @Test
  fun aFailedPageIsLoadedAgainByTheNextCall() = runClientTest {
    val api = FakeApi()
    var failures = 1
    api.on("GET", "/v1/me/holdings") {
      if (failures-- > 0) Answer.problem("request-invalid")
      else Answer.okJson(lastPage("responses/listHoldings.200"))
    }
    val client = makeClient(api)
    val holdings = client.holdings()
    veraHubException { holdings.loadNext() }
    assertEquals(1, holdings.loadNext().size)
    client.signOut()
  }
}

class RevealTest : ApiTest() {
  @Test
  fun aRevealReadsTheRevealFixture() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.ok("responses/revealBenefit.200"))
    val client = makeClient(api)
    val result = client.reveal("b-1") as RevealResult.Revealed
    assertEquals("ALPEN-7K4Q-92XD", result.holding.coupon?.code)
    assertEquals(date("2027-03-31T21:59:59.000Z"), result.holding.expiresAt)
    assertTrue(result.holding.clickOut!!.url.startsWith("https://go.verahub.de/"))
    assertEquals(date("2026-12-23T09:30:00.000Z"), result.nextRevealAt)
    client.signOut()
  }

  @Test
  fun revealOutcomes() = runClientTest {
    val cases =
      listOf(
        Triple("already-held", "2026-12-23T09:30:00.000Z", RevealResult.AlreadyHeld::class),
        Triple("cooldown", "2026-12-23T09:30:00.000Z", RevealResult.Cooldown::class),
        Triple("cooldown", null, RevealResult.AlreadyHeld::class),
        Triple("a-later-outcome", null, RevealResult.Revealed::class),
      )
    for ((outcome, nextRevealAt, expected) in cases) {
      val body =
        fixtureObject("responses/revealBenefit.200")
          .with(
            "outcome" to JsonPrimitive(outcome),
            "nextRevealAt" to nextRevealAt?.let { JsonPrimitive(it) },
          )
      val api = FakeApi()
      api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.okJson(body.toString()))
      val client = makeClient(api)
      val result = client.reveal("b-1")
      assertEquals(expected, result::class, outcome)
      if (result is RevealResult.Cooldown) assertEquals(date(nextRevealAt!!), result.nextRevealAt)
      assertEquals("ALPEN-7K4Q-92XD", result.holding?.coupon?.code)
      client.signOut()
    }
  }

  @Test
  fun problemsThatGiveNoHoldingAreResults() = runClientTest {
    val cases =
      listOf(
        "sold-out" to RevealUnavailableReason.SoldOut,
        "quota-reached" to RevealUnavailableReason.QuotaReached,
        "not-available" to RevealUnavailableReason.NotAvailable,
        "user-limit-reached" to
          RevealUnavailableReason.LimitReached(date("2026-11-24T00:00:00.000Z")),
      )
    for ((code, reason) in cases) {
      val api = FakeApi()
      api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.problem(code))
      val client = makeClient(api)
      assertEquals(RevealResult.Unavailable(reason), client.reveal("b-1"), code)
      client.signOut()
    }
  }

  @Test
  fun anUnknownConflictIsAnUnavailableResult() = runClientTest {
    val api = FakeApi()
    api.on(
      "POST",
      "/v1/me/benefits/b-1/reveal",
      Answer(409, """{"type":"/problems/later","code":"later","title":"Conflict","status":409}"""),
    )
    val client = makeClient(api)
    assertEquals(RevealResult.Unavailable(RevealUnavailableReason.Other), client.reveal("b-1"))
    client.signOut()
  }

  @Test
  fun anUnknownBenefitThrowsOfferNotFound() = runClientTest {
    val api = FakeApi()
    api.on("POST", "/v1/me/benefits/b-1/reveal", Answer.problem("benefit-not-found"))
    val client = makeClient(api)
    assertEquals(
      VeraHubException.Kind.OFFER_NOT_FOUND,
      veraHubException { client.reveal("b-1") }.kind,
    )
    client.signOut()
  }
}

class IdTest : ApiTest() {
  @Test
  fun anIdNoOfferCanHaveIsNotFoundWithoutARequest() = runClientTest {
    for (id in listOf("", ".", "..", "x".repeat(65))) {
      val api = FakeApi()
      val client = makeClient(api)
      assertEquals(
        VeraHubException.Kind.OFFER_NOT_FOUND,
        veraHubException { client.offerDetail(id) }.kind,
      )
      assertEquals(
        VeraHubException.Kind.OFFER_NOT_FOUND,
        veraHubException { client.reveal(id) }.kind,
      )
      assertTrue(api.received.all { it.path == "/v1/me/consent" })
      client.signOut()
    }
  }

  @Test
  fun anIdIsOnePathSegment() = runClientTest {
    val api = FakeApi()
    val client = makeClient(api)
    runCatching { client.offerDetail("../holdings?x") }
    runCatching { client.offerDetail("a/b%2F") }
    runCatching { client.reveal("b/../c") }
    runCatching { client.offerDetail("ä ö") }
    val paths = api.received.map { it.rawPath }.filter { it != "/v1/me/consent" }
    assertEquals(
      listOf(
        "/v1/me/offers/..%2Fholdings%3Fx",
        "/v1/me/offers/a%2Fb%252F",
        "/v1/me/benefits/b%2F..%2Fc/reveal",
        "/v1/me/offers/%C3%A4%20%C3%B6",
      ),
      paths,
    )
    client.signOut()
  }
}

class LenientListTest : ApiTest() {
  @Test
  fun anUnreadableOfferIsSkippedAndTheOthersShown() = runClientTest {
    val list = fixtureObject("responses/listOffers.200")
    val offer = list["items"]!!.jsonArray[0].jsonObject
    val broken = offer.with("id" to JsonPrimitive("broken"), "title" to null)
    val api = FakeApi()
    api.on(
      "GET",
      "/v1/me/offers",
      Answer.okJson(
        list.with("items" to JsonArray(listOf(broken, offer)), "nextCursor" to null).toString(),
      ),
    )
    val log = LogLines()
    val client = makeClient(api, log = log)
    assertEquals(
      listOf("019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70"),
      client.offers().loadNext().map { it.id },
    )
    assertTrue(log.lines.any { "Skipped an item of the offers" in it })
    client.signOut()
  }

  @Test
  fun anUnreadableOptionalImageIsLeftOut() = runClientTest {
    val list = fixtureObject("responses/listOffers.200")
    val offer = list["items"]!!.jsonArray[0].jsonObject
    val brand =
      offer["brand"]!!
        .jsonObject
        .with("logoWide" to json("""{"url": 5, "width": 768, "height": 256}"""))
    val api = FakeApi()
    api.on(
      "GET",
      "/v1/me/offers",
      Answer.okJson(
        list
          .with("items" to JsonArray(listOf(offer.with("brand" to brand))), "nextCursor" to null)
          .toString(),
      ),
    )
    val client = makeClient(api)
    val loaded = client.offers().loadNext().first()
    assertNull(loaded.brand.logoWide)
    assertEquals(512, loaded.brand.logo.width)
    client.signOut()
  }

  @Test
  fun anAnswerOfAnotherShapeIsUnexpected() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/categories", Answer.okJson("""{"items": 5}"""))
    api.on("GET", "/v1/me/holdings", Answer.okJson("not json"))
    val client = makeClient(api)
    assertEquals(VeraHubException.Kind.UNEXPECTED, veraHubException { client.categories() }.kind)
    assertEquals(
      VeraHubException.Kind.UNEXPECTED,
      veraHubException { client.holdings().loadNext() }.kind,
    )
    client.signOut()
  }
}

class ExpiredListTest : ApiTest() {
  @Test
  fun aCursorVeraHubCannotContinueEndsTheListWithListExpired() = runClientTest {
    val api = FakeApi()
    val first =
      fixtureObject("responses/listHoldings.200")
        .with("nextCursor" to JsonPrimitive("c-2"))
        .toString()
    api.on("GET", "/v1/me/holdings") { request ->
      if (request.query["cursor"] == null) Answer.okJson(first)
      else Answer.problem("cursor-invalid")
    }
    val client = makeClient(api)
    val holdings = client.holdings()
    assertEquals(1, holdings.loadNext().size)

    assertEquals(VeraHubException.Kind.LIST_EXPIRED, veraHubException { holdings.loadNext() }.kind)
    assertEquals(VeraHubException.Kind.LIST_EXPIRED, veraHubException { holdings.loadNext() }.kind)
    assertFalse(holdings.isComplete)
    assertEquals(2, api.received("GET", "/v1/me/holdings").size)
    client.signOut()
  }

  @Test
  fun cursorInvalidOnAFirstPageIsUnexpected() = runClientTest {
    val api = FakeApi()
    api.on("GET", "/v1/me/holdings", Answer.problem("cursor-invalid"))
    val client = makeClient(api)
    assertEquals(
      VeraHubException.Kind.UNEXPECTED,
      veraHubException { client.holdings().loadNext() }.kind,
    )
    client.signOut()
  }
}
