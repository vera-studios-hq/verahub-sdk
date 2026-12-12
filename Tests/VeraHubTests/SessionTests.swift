import Foundation
import Testing

@testable import VeraHub

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

/// The API as it treats tokens: each token belongs to one user, and `VeraHub-Expected-User`
/// naming someone else is refused. Each user's coupon codes are their own.
func usersAPI(tokens: [String: String], expired: Set<String> = []) -> FakeAPI {
  let api = FakeAPI()
  api.on("GET", "/v1/me/coupon-codes") { request in
    guard let token = request.token, let owner = tokens[token] else {
      return .problem("user-token-invalid")
    }
    if expired.contains(token) { return .problem("user-token-expired") }
    if let expected = request.headers["VeraHub-Expected-User"], expected != owner {
      return .problem("user-mismatch")
    }
    return .ok(json: couponCodesPage(code: "CODE-OF-\(owner)"))
  }
  return api
}

func couponCodesPage(code: String) -> String {
  lastPage("responses/listCouponCodes.200").replacingOccurrences(
    of: "ALPEN-7K4Q-92XD", with: code)
}

@Suite struct SessionTests {
  @Test func theLogNamesARequestByItsMethodAndEncodedPathWithoutItsQuery() {
    // Each segment encoded byte by byte (RFC 3986): `/` %2F, `%` %25, `?` %3F, space %20, é %C3%A9.
    #expect(
      Session.logName(.get("offers", "a/b%?x é", query: [URLQueryItem(name: "cursor", value: "c")]))
        == "GET /v1/me/offers/a%2Fb%25%3Fx%20%C3%A9")
    #expect(Session.logName(.post("coupon-codes")) == "POST /v1/me/coupon-codes")
  }

  @Test func aSecondUserNeverSeesTheFirstUsersCouponCodes() async throws {
    let api = usersAPI(tokens: ["token-a": "user-a", "token-b": "user-b"])
    let first = makeClient(api, userId: "user-a", token: TokenCallback("token-a"))
    #expect(try await first.couponCodes().loadNext().first?.code == "CODE-OF-user-a")
    first.signOut()

    // The second user's client gets a callback that still returns the first user's token.
    let second = makeClient(api, userId: "user-b", token: TokenCallback("token-a", "token-b"))
    let error = await veraHubError { try await second.couponCodes().loadNext() }
    #expect(error?.kind == .userMismatch)

    // Once the callback returns the right token, the second user sees their own.
    #expect(try await second.couponCodes().loadNext().first?.code == "CODE-OF-user-b")
  }

  @Test func aSignedOutClientShowsNothingAndRefusesCalls() async throws {
    let api = usersAPI(tokens: ["token-a": "user-a"])
    let gate = Gate()
    api.on("GET", "/v1/me/categories") { _ in
      await gate.wait()
      return .ok("responses/listCategories.200")
    }
    let client = makeClient(api, userId: "user-a", token: TokenCallback("token-a"))
    let pending = Task { try await client.categories() }
    await eventually("the request to be sent") { !api.received("GET", "/v1/me/categories").isEmpty }

    client.signOut()
    await gate.open()

    let late = await veraHubError { try await pending.value }
    #expect(late?.kind == .signedOut)
    let after = await veraHubError { try await client.couponCodes().loadNext() }
    #expect(after?.kind == .signedOut)
  }

  @Test func concurrentFirstRequestsAskTheCallbackOnce() async throws {
    let api = usersAPI(tokens: ["token-a": "user-a"])
    let token = TokenCallback("token-a")
    let client = makeClient(api, userId: "user-a", token: token)

    async let a = client.couponCodes().loadNext()
    async let b = client.couponCodes().loadNext()
    async let c = client.couponCodes().loadNext()
    _ = try await [a, b, c]

    #expect(token.calls == 1)
  }

  @Test func anExpiredTokenIsRefreshedOnceAndTheRequestRetried() async throws {
    let api = usersAPI(tokens: ["old": "user-a", "new": "user-a"], expired: ["old"])
    let token = TokenCallback("old", "new")
    let client = makeClient(api, userId: "user-a", token: token)

    #expect(try await client.couponCodes().loadNext().count == 1)
    #expect(token.calls == 2)
    #expect(api.received("GET", "/v1/me/coupon-codes").map(\.token) == ["old", "new"])
  }

  @Test func concurrentRequestsShareOneRefresh() async throws {
    let api = usersAPI(tokens: ["old": "user-a", "new": "user-a"], expired: ["old"])
    let token = TokenCallback("old", "new")
    let client = makeClient(api, userId: "user-a", token: token)
    _ = try await client.couponCodes().loadNext()

    async let a = client.couponCodes().loadNext()
    async let b = client.couponCodes().loadNext()
    _ = try await [a, b]
    #expect(token.calls == 2)
  }

  @Test func aCallbackThatKeepsReturningExpiredTokensFailsAfterOneRefresh() async throws {
    let api = usersAPI(tokens: ["old": "user-a"], expired: ["old"])
    let token = TokenCallback("old")
    let error = await veraHubError {
      try await makeClient(api, userId: "user-a", token: token).couponCodes().loadNext()
    }
    #expect(error?.kind == .misconfigured)
    #expect(error?.problemCode == "user-token-expired")
    #expect(api.received("GET", "/v1/me/coupon-codes").count == 2)
  }

  @Test func aCallbackErrorIsRethrownUnchanged() async throws {
    struct BackendDown: Error {}
    let client = VeraHubClient(
      userId: "u-1", benefitKinds: [.coupon],
      consent: Consent(analytics: false, personalisation: false),
      token: { _ in throw BackendDown() }, transport: FakeAPI(), clock: ManualClock())
    await #expect(throws: BackendDown.self) { try await client.categories() }
  }

  @Test(arguments: ["", "t-1\n", "t 1\r", "tök"])
  func aCallbackValueThatCannotBeATokenIsNeverSent(value: String) async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories", .ok("responses/listCategories.200"))
    let usable = Locked(false)
    let client = VeraHubClient(
      userId: "u-1", benefitKinds: [.coupon],
      consent: Consent(analytics: false, personalisation: false),
      token: { _ in usable.withLock { $0 } ? "t-2" : value }, transport: api, clock: ManualClock())

    let error = await veraHubError { try await client.categories() }

    #expect(error?.kind == .misconfigured)
    #expect(value.isEmpty || !"\(error.map { "\($0)" } ?? "")".contains(value))
    #expect(api.received.isEmpty)
    // The value is dropped: the next call asks the callback again.
    usable.withLock { $0 = true }
    #expect(try await client.categories().isEmpty == false)
    #expect(api.received.allSatisfy { $0.token == "t-2" })
  }

  @Test func aCallbackThatCancelsItselfFailsTheCallAsUnexpected() async throws {
    let client = VeraHubClient(
      userId: "u-1", benefitKinds: [.coupon],
      consent: Consent(analytics: false, personalisation: false),
      token: { _ in throw CancellationError() }, transport: FakeAPI(), clock: ManualClock())
    let error = await veraHubError { try await client.categories() }
    #expect(error?.kind == .unexpected)
    #expect(error?.status == nil)
  }

  @Test func anInvalidUserIdFailsWithoutARequest() async throws {
    let api = FakeAPI()
    let error = await veraHubError {
      try await makeClient(api, userId: "-starts-with-a-dash").categories()
    }
    #expect(error?.kind == .misconfigured)
    #expect(api.received("GET", "/v1/me/categories").isEmpty)
  }

  @Test(arguments: [
    ("user-token-invalid", VeraHubError.Kind.misconfigured),
    ("user-not-found", .userDeleted),
    ("sdk-unsupported", .sdkUnsupported),
    ("offer-not-found", .offerNotFound),
    ("request-invalid", .unexpected),
    ("cursor-invalid", .unexpected),
    ("internal-server-error", .serviceUnavailable),
    ("rate-limited", .rateLimited),
  ])
  func problemFixturesBecomeTheirErrors(code: String, kind: VeraHubError.Kind) async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers/o-1", .problem(code, headers: ["X-Request-Id": "req-x"]))
    let clock = ManualClock()
    let client = makeClient(api, clock: clock)
    let call = Task { try await client.offerDetail(offerId: "o-1") }
    // Transient problems are retried; let the retries' waits pass.
    let retrying = Task {
      while !Task.isCancelled {
        clock.advance(by: 2)
        try? await Task.sleep(nanoseconds: 2_000_000)
      }
    }
    defer { retrying.cancel() }
    let error = await veraHubError { try await call.value }
    #expect(error?.kind == kind)
    // A plain HTTP error, such as `internal-server-error`, carries no code.
    #expect(
      error?.problemCode == (json(fixture("problems/\(code)")) as! [String: Any])["code"] as? String
    )
    #expect(error?.requestId == "req-x")
  }

  @Test func aTransientProblemIsRetriedAfterItsRetryAfter() async throws {
    let api = FakeAPI()
    let answers = Locked([
      Answer.problem("rate-limited", headers: ["Retry-After": "2"]),
      .ok("responses/listCategories.200"),
    ])
    api.on("GET", "/v1/me/categories") { _ in answers.withLock { $0.removeFirst() } }
    let clock = ManualClock()
    let call = Task { try await makeClient(api, clock: clock).categories() }
    await eventually("the first attempt") {
      api.received("GET", "/v1/me/categories").count == 1 && clock.waiting >= 2
    }

    clock.advance(by: 1.9)
    await settle()
    #expect(api.received("GET", "/v1/me/categories").count == 1)
    clock.advance(by: 0.1)

    #expect(try await call.value.count > 0)
    #expect(api.received("GET", "/v1/me/categories").count == 2)
  }

  @Test func aLongRetryAfterFailsAtOnce() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories", .problem("rate-limited", headers: ["Retry-After": "120"]))
    let error = await veraHubError { try await makeClient(api).categories() }
    #expect(error?.kind == .rateLimited)
    #expect(error?.retryAfter == 120)
    #expect(api.received("GET", "/v1/me/categories").count == 1)
  }

  @Test func aRateLimitedRevealSaysWhenToTryAgain() async throws {
    // Reveals have a lower limit of their own; its `Retry-After` can be up to a minute.
    let api = FakeAPI()
    api.on(
      "POST", "/v1/me/coupon-codes", .problem("rate-limited", headers: ["Retry-After": "45"]))
    let error = await veraHubError { try await makeClient(api).reveal(couponId: "c-1") }
    #expect(error?.kind == .rateLimited)
    #expect(error?.problemCode == "rate-limited")
    // The API's detail reaches the developer: a refused credential is limited the same way.
    #expect(
      error?.message.contains(
        (json(fixture("problems/rate-limited")) as! [String: Any])["detail"] as! String) == true)
    #expect(error?.retryAfter == 45)
    #expect(api.received("POST", "/v1/me/coupon-codes").count == 1)
  }

  @Test func anAbsurdRetryAfterIsCappedAtADay() async throws {
    let api = FakeAPI()
    api.on(
      "GET", "/v1/me/categories",
      .problem("rate-limited", headers: ["Retry-After": "18446744073709551615"]))
    let error = await veraHubError { try await makeClient(api).categories() }
    #expect(error?.retryAfter == 86_400)
    #expect(error?.description.contains("86400") == true)
  }

  /// `Retry-After` is whole seconds in the spec; another form is ignored, and the client waits
  /// by its own backoff instead.
  @Test(arguments: ["5.5", "-1", "Wed, 21 Oct 2026 07:28:00 GMT"])
  func aRetryAfterInAnotherFormIsIgnored(value: String) async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories", .problem("rate-limited", headers: ["Retry-After": value]))
    let clock = ManualClock()
    let call = Task { try await makeClient(api, clock: clock).categories() }
    let retrying = Task {
      while !Task.isCancelled {
        clock.advance(by: 2)
        try? await Task.sleep(nanoseconds: 2_000_000)
      }
    }
    defer { retrying.cancel() }
    let error = await veraHubError { try await call.value }
    #expect(error?.kind == .rateLimited)
    #expect(error?.retryAfter == nil)
    #expect(api.received("GET", "/v1/me/categories").count == Session.attempts)
  }

  @Test func anErrorWithoutRetryAfterNamesNoWait() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories", .problem("request-invalid"))
    let error = await veraHubError { try await makeClient(api).categories() }
    #expect(error?.retryAfter == nil)
  }

  @Test func withoutAConnectionTheCallFailsWithNoConnection() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/categories") { _ in throw URLError(.notConnectedToInternet) }
    let error = await veraHubError { try await makeClient(api).categories() }
    #expect(error?.kind == .noConnection)
  }
}

@Suite struct RevealTests {
  @Test(arguments: [(201, true), (200, false)])
  func aRevealReadsTheCouponCodeAndWhetherItIsNew(status: Int, created: Bool) async throws {
    let api = FakeAPI()
    api.on(
      "POST", "/v1/me/coupon-codes",
      Answer(status: status, body: fixture("responses/revealCoupon.\(status)")))
    let result = try await makeClient(api).reveal(couponId: "c-1")
    guard case .revealed(let couponCode, let isNew) = result else {
      Issue.record("expected revealed, got \(result)")
      return
    }
    #expect(isNew == created)
    #expect(couponCode.code == "ALPEN-7K4Q-92XD")
    #expect(couponCode.expiresAt == date("2027-03-31T21:59:59.000Z"))
    #expect(couponCode.clickOut.url.host == "go.verahub.de")
    #expect(couponCode.coupon.nextRevealAt == date("2026-12-23T09:30:00.000Z"))
    #expect(result.couponCode == couponCode)
  }

  @Test func aRevealOfAListedCouponNamesItsFeedLoad() async throws {
    let api = FakeAPI()
    api.on("GET", "/v1/me/offers", .ok(json: lastPage("responses/listOffers.200")))
    api.on(
      "POST", "/v1/me/coupon-codes",
      Answer(status: 201, body: fixture("responses/revealCoupon.201")))
    let client = makeClient(api)
    let offer = try #require(try await client.offers().loadNext().first)

    _ = try await client.reveal(offer.coupons[0])
    _ = try await client.reveal(couponId: offer.coupons[0].id)

    let bodies = api.received("POST", "/v1/me/coupon-codes").map(\.bodyJSON)
    #expect(bodies[0] as NSDictionary == json(fixture("requests/revealCoupon")) as! NSDictionary)
    #expect(bodies[1] as NSDictionary == ["couponId": offer.coupons[0].id] as NSDictionary)
  }

  @Test(arguments: [
    ("sold-out", RevealUnavailableReason.soldOut),
    ("quota-reached", .quotaReached),
    ("not-available", .notAvailable),
  ])
  func problemsThatGiveNoCouponCodeAreResults(code: String, reason: RevealUnavailableReason)
    async throws
  {
    let api = FakeAPI()
    api.on("POST", "/v1/me/coupon-codes", .problem(code))
    #expect(try await makeClient(api).reveal(couponId: "c-1") == .unavailable(reason))
  }

  @Test func anUnknownConflictIsAnUnavailableResult() async throws {
    let api = FakeAPI()
    api.on(
      "POST", "/v1/me/coupon-codes",
      Answer(
        status: 409,
        body: Data(
          #"{"type":"/problems/later","code":"later","title":"Conflict","status":409}"#.utf8)))
    #expect(try await makeClient(api).reveal(couponId: "c-1") == .unavailable(.other))
  }

  @Test func aRefusalCodeOnAnotherStatusThanConflictIsAnError() async throws {
    let api = FakeAPI()
    api.on(
      "POST", "/v1/me/coupon-codes",
      Answer(
        status: 400,
        body: Data(
          #"{"type":"/problems/sold-out","code":"sold-out","title":"Bad Request","status":400}"#
            .utf8)))
    let error = await veraHubError { try await makeClient(api).reveal(couponId: "c-1") }
    #expect(error?.kind == .unexpected)
  }

  @Test func anUnknownCouponThrowsCouponNotFound() async throws {
    let api = FakeAPI()
    api.on("POST", "/v1/me/coupon-codes", .problem("coupon-not-found"))
    let client = makeClient(api)
    let error = await veraHubError { try await client.reveal(couponId: "c-1") }
    #expect(error?.kind == .couponNotFound)
    #expect(error?.status == 422)
    // An id no coupon can have is not sent.
    for id in ["", String(repeating: "a", count: 65), String(repeating: "e\u{301}", count: 40)] {
      #expect(await veraHubError { try await client.reveal(couponId: id) }?.kind == .couponNotFound)
    }
    #expect(api.received("POST", "/v1/me/coupon-codes").count == 1)
  }
}

/// Holds a fake answer back until a test opens it.
actor Gate {
  private var isOpen = false
  private var waiting: [CheckedContinuation<Void, Never>] = []

  func wait() async {
    if isOpen { return }
    await withCheckedContinuation { waiting.append($0) }
  }

  func open() {
    isOpen = true
    for continuation in waiting { continuation.resume() }
    waiting.removeAll()
  }
}
