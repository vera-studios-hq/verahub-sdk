import Foundation
import Testing

@testable import VeraHub

@Suite struct CatalogueTests {
  @Test func offersReadTheListFixture() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok(json: lastPage("responses/listOffers.200")))
    let offers = try await makeClient(api).offers().loadNext()

    let offer = try #require(offers.first)
    #expect(offers.count == 1)
    #expect(offer.id == "019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")
    #expect(offer.brand.name == "Alpenwerk")
    #expect(
      offer.brand.logo.url.absoluteString
        == "https://media.verahub.io/images/SGkF4cIZ14_S38VuidZ6QA.webp")
    #expect(offer.brand.logoWide?.width == 768)
    #expect(offer.subline == "Für die ganze Familie")
    #expect(offer.images.tall.height == 1440)
    #expect(offer.categories.map(\.key) == ["sports-outdoors", "fashion"])
    #expect(offer.coupons.map(\.valueText) == ["25 %", "10 %"])
    #expect(offer.coupons[0].id == "019a8f2e-5b10-7a42-8c1d-6e2f9b3a7c05")
    #expect(offer.coupons[0].endsAt == date("2027-03-31T21:59:59.000Z"))
    #expect(offer.coupons[0].nextRevealAt == date("2026-12-23T09:30:00.000Z"))
    #expect(
      offer.coupons[0].clickOut.url.absoluteString
        == "https://go.verahub.de/c/Z_5x3itlMvapTalKrIRGLVRHZb_y2YHV")
    #expect(offer.coupons[1].conditions == nil)
    #expect(offer.coupons[1].nextRevealAt == nil)
    #expect(offer.feedId == "AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc")
  }

  @Test func offerDetailReadsTheDetailFixtureAndKeepsTheFeedLoad() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok(json: lastPage("responses/listOffers.200")))
    api.on(
      "GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70", .ok("responses/getOffer.200"))
    let client = makeClient(api)
    let offer = try #require(try await client.offers().loadNext().first)

    let detail = try await client.offerDetail(for: offer)

    #expect(detail.offer.title == "25 % auf Wanderschuhe")
    #expect(detail.offer.feedId == offer.feedId)
    // The detail names the feed load it was opened from, so opens trace back to the list.
    #expect(
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0]
        .query["feedId"] == ["AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc"])
    #expect(detail.offer.coupons.map(\.id) == offer.coupons.map(\.id))
    #expect(detail.offer.coupons[0].nextRevealAt == date("2026-12-23T09:30:00.000Z"))
    let held = try #require(detail.couponCodes.first)
    #expect(held.code == "ALPEN-7K4Q-92XD")
    #expect(held.coupon.id == detail.offer.coupons[0].id)
    #expect(held.offer.isListed)
  }

  @Test func offerDetailByIdHasNoFeedLoad() async throws {
    let api = FakeAPI()
    api.on(
      "GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70", .ok("responses/getOffer.200"))
    let detail = try await makeClient(api).offerDetail(
      offerId: "019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")
    #expect(detail.offer.feedId == nil)
    #expect(
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0]
        .query["feedId"] == nil)
  }

  @Test func offerDetailByIdAndFeedIdNamesThatFeedLoad() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok(json: lastPage("responses/listOffers.200")))
    api.on(
      "GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70", .ok("responses/getOffer.200"))
    let client = makeClient(api)
    let listed = try #require(try await client.offers().loadNext().first)
    // The app keeps only plain values between its list and its detail screen.
    let (offerId, feedId) = (listed.id, listed.feedId)

    let detail = try await client.offerDetail(offerId: offerId, feedId: feedId)

    #expect(detail.offer.feedId == "AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc")
    #expect(
      api.received("GET", "/v1/me/offers/019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")[0]
        .query["feedId"] == ["AQEBmo8wHkR8CbKoXW8-nBonaSLSpIw-H6BbfSnkwGqR89K45Fc"])
    // The same offer as opened from the list itself.
    #expect(try await client.offerDetail(for: listed).offer == detail.offer)
  }

  @Test func offerDetailLeavesOutAnEmptyOrOverlongFeedId() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers/o-1", .ok("responses/getOffer.200"))
    let client = makeClient(api)
    // VeraHub takes up to 64 code points: 40 "é" written as e and a combining accent are 80.
    let leftOut = [
      nil, "", String(repeating: "a", count: 65), String(repeating: "ä", count: 65),
      String(repeating: "e\u{301}", count: 40),
    ]
    for feedId in leftOut {
      #expect(try await client.offerDetail(offerId: "o-1", feedId: feedId).offer.feedId == nil)
    }
    let sent = [String(repeating: "a", count: 64), String(repeating: "😀", count: 64)]
    for feedId in sent {
      #expect(try await client.offerDetail(offerId: "o-1", feedId: feedId).offer.feedId == feedId)
    }
    #expect(
      api.received("GET", "/v1/me/offers/o-1").map { $0.query["feedId"] }
        == leftOut.map { _ in nil } + sent.map { [$0] })
  }

  @Test func categoriesReadTheCategoryFixture() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories", .ok("responses/listCategories.200"))
    let categories = try await makeClient(api).categories()
    #expect(
      categories.first
        == CategorySummary(key: "fashion", name: "Mode & Accessoires", offerCount: 12))
    #expect(
      categories.count
        == (json(fixture("responses/listCategories.200")) as! [String: [Any]])["items"]!.count)
  }

  @Test func couponCodesReadTheCouponCodeFixtures() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/coupon-codes", .ok(json: lastPage("responses/listCouponCodes.200")))
    api.on(
      "GET", "/v1/me/coupon-codes/019a8f2e-7c41-7d30-9b5e-3f0c2a6d8e14",
      .ok("responses/getCouponCode.200"))
    let client = makeClient(api)

    let couponCodes = try await client.couponCodes().loadNext()
    let one = try await client.couponCode(couponCodeId: "019a8f2e-7c41-7d30-9b5e-3f0c2a6d8e14")

    let listed = try #require(couponCodes.first)
    #expect(listed == one)
    #expect(one.code == "ALPEN-7K4Q-92XD")
    #expect(one.revealedAt == date("2026-11-23T09:30:00.000Z"))
    #expect(one.expiresAt == date("2027-03-31T21:59:59.000Z"))
    #expect(one.isExpired == false)
    #expect(
      one.clickOut.url.absoluteString == "https://go.verahub.de/c/Z_5x3itlMvapTalKrIRGLVRHZb_y2YHV")
    #expect(one.coupon.title == "25 % auf Wanderschuhe")
    #expect(one.coupon.nextRevealAt == date("2026-12-23T09:30:00.000Z"))
    #expect(one.offer.id == "019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70")
    #expect(one.offer.isListed)
    #expect(one.offer.brand.name == "Alpenwerk")
  }

  @Test func aCouponCodeTheUserDoesNotHoldIsCouponCodeNotFound() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/coupon-codes/cc-1", .problem("coupon-code-not-found"))
    let client = makeClient(api)
    #expect(
      await veraHubError { try await client.couponCode(couponCodeId: "cc-1") }?.kind
        == .couponCodeNotFound)
    // An id no coupon code can have is not sent.
    for id in ["", ".", "..", String(repeating: "a", count: 65)] {
      #expect(
        await veraHubError { try await client.couponCode(couponCodeId: id) }?.kind
          == .couponCodeNotFound)
    }
    #expect(api.received.filter { $0.path.hasPrefix("/v1/me/coupon-codes") }.count == 1)
  }

  @Test func everyRequestNamesTheUserTheSdkAndTheBenefitKinds() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok(json: lastPage("responses/listOffers.200")))
    api.on("GET", "/v1/me/categories", .ok("responses/listCategories.200"))
    api.on("GET", "/v1/me/coupon-codes", .ok(json: lastPage("responses/listCouponCodes.200")))
    api.on("GET", "/v1/me/coupon-codes/cc-1", .ok("responses/getCouponCode.200"))
    api.on("GET", "/v1/me/offers/o-1", .ok("responses/getOffer.200"))
    api.on(
      "POST", "/v1/me/coupon-codes",
      Answer(status: 201, body: fixture("responses/revealCoupon.201")))
    let client = makeClient(api, userId: "u-48151623", token: TokenCallback("t-a"))

    _ = try await client.offers(category: "fashion").loadNext()
    _ = try await client.categories()
    _ = try await client.couponCodes().loadNext()
    _ = try await client.couponCode(couponCodeId: "cc-1")
    _ = try await client.offerDetail(offerId: "o-1")
    _ = try await client.reveal(couponId: "c-1")
    client.updateConsent(Consent(analytics: false, personalisation: false))
    await eventually("the consent change") { api.received("PUT", "/v1/me/consent").count == 2 }

    let calls = api.received
    #expect(calls.count == 8)
    for call in calls {
      #expect(call.headers["Authorization"] == "Bearer t-a")
      #expect(call.headers["VeraHub-Expected-User"] == "u-48151623")
      #expect(call.headers["VeraHub-Benefit-Kinds"] == "coupon")
      #expect(call.query["benefitKinds"] == nil)
      let names = headerNames(try #require(call.headers["VeraHub-Client"]))
      #expect(Set(names).isSubset(of: ["sdk", "os", "app", "build", "device", "locale", "tz"]))
      #expect(
        call.headers["VeraHub-Client"]?.hasPrefix(
          "sdk=\"swift/\(VeraHubClient.sdkVersion)\", os=\"") == true)
    }
    #expect(api.received("GET", "/v1/me/offers")[0].query["category"] == ["fashion"])
    #expect(api.received("POST", "/v1/me/coupon-codes")[0].query.isEmpty)
  }

  @Test func aClientWithoutBenefitKindsSendsNothing() async throws {
    let api = FakeAPI()
    let client = makeClient(api, benefitKinds: [])

    let error = await veraHubError { try await client.categories() }

    #expect(error?.kind == .misconfigured)
    #expect(await veraHubError { try await client.reveal(couponId: "c-1") }?.kind == .misconfigured)
    await settle()
    #expect(api.received.isEmpty)
  }

  /// The member names of an RFC 9651 dictionary of strings; commas inside a quoted value
  /// (a device such as `Mac14,2`) do not separate members.
  private func headerNames(_ header: String) -> [String] {
    var names: [String] = []
    var member = ""
    var quoted = false
    var escaped = false
    for character in header + "," {
      if character == "," && !quoted {
        names.append(
          String(member.split(separator: "=", maxSplits: 1)[0]).trimmingCharacters(
            in: .whitespaces))
        member = ""
        continue
      }
      member.append(character)
      if escaped {
        escaped = false
      } else if quoted && character == "\\" {
        escaped = true
      } else if character == "\"" {
        quoted.toggle()
      }
    }
    return names
  }

  @Test func clientHeaderValuesAreAsciiStringsOfAtMost128Characters() {
    #expect(ClientContext.quoted("Zürich \"x\" \\") == #""Z?rich \"x\" \\""#)
    #expect(ClientContext.quoted(String(repeating: "a", count: 200)).count == 130)
    #expect(ClientContext.bcp47("de_DE") == "de-DE")
    #expect(ClientContext.bcp47("en_US@calendar=japanese") == "en-US")
  }

  @Test func pagingFollowsTheCursorAndKeepsTheFirstPagesFeedLoad() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers") { request in
      request.query["cursor"] == nil
        ? .ok(json: page(offerIds: ["o-1", "o-2"], feedId: "feed-a", next: "c-2"))
        : .ok(json: page(offerIds: ["o-3"], feedId: "feed-b", next: nil))
    }
    let offers = makeClient(api).offers()

    let first = try await offers.loadNext()
    #expect(await offers.isComplete == false)
    let second = try await offers.loadNext()
    let third = try await offers.loadNext()

    #expect(first.map(\.id) == ["o-1", "o-2"])
    #expect(second.map(\.id) == ["o-3"])
    #expect(third.isEmpty)
    #expect(await offers.isComplete)
    #expect(await offers.items.map(\.id) == ["o-1", "o-2", "o-3"])
    #expect(Set((first + second).map(\.feedId)) == ["feed-a"])
    #expect(api.received("GET", "/v1/me/offers").map { $0.query["cursor"] ?? [] } == [[], ["c-2"]])
  }

  @Test func everyPageOfAListAsksForTheChosenPageSize() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers") { request in
      request.query["cursor"] == nil
        ? .ok(json: page(offerIds: ["o-1", "o-2"], feedId: "feed-a", next: "c-2"))
        : .ok(json: page(offerIds: ["o-3"], feedId: "feed-a", next: nil))
    }
    api.on("GET", "/v1/me/coupon-codes") { request in
      var list = json(fixture("responses/listCouponCodes.200")) as! [String: Any]
      if request.query["cursor"] == nil { list["nextCursor"] = "h-2" }
      return Answer(status: 200, body: try JSONSerialization.data(withJSONObject: list))
    }
    let client = makeClient(api)

    let offers = client.offers(category: "fashion", pageSize: 2)
    try await offers.loadNext()
    try await offers.loadNext()
    let couponCodes = client.couponCodes(pageSize: 3)
    try await couponCodes.loadNext()
    try await couponCodes.loadNext()

    #expect(api.received("GET", "/v1/me/offers").map { $0.query["limit"] } == [["2"], ["2"]])
    #expect(
      api.received("GET", "/v1/me/coupon-codes").map { $0.query["limit"] } == [["3"], ["3"]])
  }

  @Test func withoutAPageSizeNoLimitIsSent() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok("responses/listOffers.200"))
    api.on("GET", "/v1/me/coupon-codes", .ok("responses/listCouponCodes.200"))
    let client = makeClient(api)

    try await client.offers().loadNext()
    try await client.couponCodes().loadNext()

    #expect(api.received.filter { $0.method == "GET" }.allSatisfy { $0.query["limit"] == nil })
  }

  @Test(arguments: [(0, "1"), (-3, "1"), (101, "100"), (Int.max, "100")])
  func aPageSizeOutsideTheAPIsRangeIsKeptInIt(pageSize: Int, limit: String) async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok("responses/listOffers.200"))
    api.on("GET", "/v1/me/coupon-codes", .ok("responses/listCouponCodes.200"))
    let client = makeClient(api)

    try await client.offers(pageSize: pageSize).loadNext()
    try await client.couponCodes(pageSize: pageSize).loadNext()

    let limits = api.received.filter { $0.method == "GET" }.map { $0.query["limit"] }
    #expect(limits == [[limit], [limit]])
  }

  @Test func concurrentPageLoadsReturnEachPageOnce() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers") { request in
      let cursor = request.query["cursor"]?.first
      let index = cursor.map { Int($0.dropFirst(2))! } ?? 1
      return .ok(
        json: page(offerIds: ["o-\(index)"], feedId: "f", next: index < 3 ? "c-\(index + 1)" : nil))
    }
    let offers = makeClient(api).offers()

    async let a = offers.loadNext()
    async let b = offers.loadNext()
    async let c = offers.loadNext()
    let pages = try await [a, b, c]

    #expect(pages.flatMap { $0 }.map(\.id).sorted() == ["o-1", "o-2", "o-3"])
  }

  @Test func aFailedPageIsLoadedAgainByTheNextCall() async throws {
    let api = FakeAPI()
    let failures = Locked(1)
    api.on("GET", "/v1/me/coupon-codes") { _ in
      failures.withLock { failures in
        defer { failures -= 1 }
        return failures > 0
          ? .problem("request-invalid") : .ok(json: lastPage("responses/listCouponCodes.200"))
      }
    }
    let couponCodes = makeClient(api).couponCodes()
    await #expect(throws: VeraHubError.self) { try await couponCodes.loadNext() }
    #expect(try await couponCodes.loadNext().count == 1)
  }
}

/// A list fixture without its `nextCursor`, as the last page.
func lastPage(_ name: String) -> String {
  var list = json(fixture(name)) as! [String: Any]
  list.removeValue(forKey: "nextCursor")
  return String(decoding: try! JSONSerialization.data(withJSONObject: list), as: UTF8.self)
}

/// An offer list page of copies of the fixture's offer.
func page(offerIds: [String], feedId: String, next: String?) -> String {
  let list = json(fixture("responses/listOffers.200")) as! [String: Any]
  let offer = (list["items"] as! [[String: Any]])[0]
  var page: [String: Any] = [
    "items": offerIds.map { id in offer.merging(["id": id]) { $1 } }, "feedId": feedId,
  ]
  if let next { page["nextCursor"] = next }
  return String(decoding: try! JSONSerialization.data(withJSONObject: page), as: UTF8.self)
}

func date(_ text: String) -> Date { ISODate.parse(text)! }
