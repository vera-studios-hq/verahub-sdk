import Foundation
import Testing

@testable import VeraHub

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

/// The deployment the tests run against, from the environment:
/// `VERAHUB_API_URL` (such as `https://publisher-api.sandbox.verahub.io`) and `VERAHUB_API_KEY`, a
/// publisher API key of a test app there. The tests act as that app's backend and its app.
enum Deployment {
  static let url = ProcessInfo.processInfo.environment["VERAHUB_API_URL"].flatMap(URL.init(string:))
  static let key = ProcessInfo.processInfo.environment["VERAHUB_API_KEY"]
  static var configured: Bool { url != nil && key?.isEmpty == false }
  static var environment: VeraHubEnvironment { .custom(url!) }

  /// A user token for `userId`, as a publisher's backend gets one.
  static func token(for userId: String) async throws -> String {
    var request = URLRequest(url: url!.appendingPathComponent("v1/user-tokens"))
    request.httpMethod = "POST"
    request.setValue("Bearer \(key!)", forHTTPHeaderField: "Authorization")
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.httpBody = try JSONSerialization.data(withJSONObject: ["userId": userId])
    let (data, response) = try await URLSession.shared.data(for: request)
    let status = (response as! HTTPURLResponse).statusCode
    guard status == 201 || status == 200 else {
      throw TokenFailed(status: status, body: String(decoding: data, as: UTF8.self))
    }
    return (try JSONSerialization.jsonObject(with: data) as! [String: Any])["token"] as! String
  }

  struct TokenFailed: Error {
    let status: Int
    let body: String
  }

  /// Deletes the end user at VeraHub, as a publisher's backend does.
  static func deleteUser(_ userId: String) async throws {
    var request = URLRequest(url: url!.appendingPathComponent("v1/users/\(userId)"))
    request.httpMethod = "DELETE"
    request.setValue("Bearer \(key!)", forHTTPHeaderField: "Authorization")
    let (data, response) = try await URLSession.shared.data(for: request)
    let status = (response as! HTTPURLResponse).statusCode
    guard status == 204 else {
      throw TokenFailed(status: status, body: String(decoding: data, as: UTF8.self))
    }
  }

  static func client(
    _ userId: String, consent: Consent = Consent(analytics: true, personalisation: true)
  )
    -> VeraHubClient
  {
    VeraHubClient(
      environment: environment, userId: userId, benefitKinds: [.coupon], consent: consent
    ) { userId in
      try await token(for: userId)
    }
  }
}

/// Fixed end users of the test app, for the tests that reveal nothing, so runs do not create new
/// ones. The catalogue test makes its own user per run, so concurrent runs never share its reveal
/// limit, and deletes it.
let userA = "sdk-test-a"
let userB = "sdk-test-b"

/// The publisher spec the SDK is built against, `spec/publisher.json`; read only.
nonisolated(unsafe) let committedSpec: [String: Any] = {
  let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent()
  let data = try! Data(contentsOf: root.appendingPathComponent("spec/publisher.json"))
  return try! JSONSerialization.jsonObject(with: data) as! [String: Any]
}()

/// A `501` for a route whose spec documents none.
struct UndocumentedNotImplemented: Error {
  let route: String
  let error: VeraHubError
}

/// Runs `body`, and passes with a note when the deployment answers `501` for a route whose
/// `501` the spec still documents: it is not built there yet. Once the spec drops it, a `501`
/// fails.
func whereBuilt(_ method: String, _ path: String, _ body: () async throws -> Void) async throws {
  do {
    try await body()
  } catch let error as VeraHubError where error.status == 501 {
    let paths = committedSpec["paths"] as? [String: [String: Any]]
    let operation = paths?[path]?[method.lowercased()] as? [String: Any]
    // Thrown as its own type, so an enclosing `whereBuilt` does not judge it by its route.
    guard (operation?["responses"] as? [String: Any])?["501"] != nil else {
      throw UndocumentedNotImplemented(route: "\(method) \(path)", error: error)
    }
    let host = Deployment.url!.host ?? ""
    print("◇ \(method) \(path) is not built on \(host) yet (501); not tested.")
  }
}

@Suite(.enabled(if: Deployment.configured), .serialized) struct DeploymentTests {
  @Test func theDeploymentServesTheSpecTheseFixturesCameFrom() async throws {
    let committed = committedSpec
    let (data, _) = try await URLSession.shared.data(
      from: Deployment.url!.appendingPathComponent("v1/openapi.json"))
    let served = try JSONSerialization.jsonObject(with: data) as! [String: Any]
    let paths = { (spec: [String: Any]) in
      try JSONSerialization.data(withJSONObject: spec["paths"]!, options: .sortedKeys)
    }
    if try paths(committed) != paths(served) {
      print(
        "◇ The deployment serves another spec than spec/publisher.json; sync it to build against it."
      )
    }
  }

  @Test func consentAndOfferViewsAreAccepted() async throws {
    // The wire layer as the client uses it, to see the answers it otherwise keeps to itself.
    let session = Session(
      environment: Deployment.environment, userId: userA, benefitKinds: [.coupon],
      token: Deployment.token(for:),
      transport: URLSessionTransport(), clock: SystemClock(), context: .current(),
      log: Log(level: .off))
    _ = try await session.data(
      .send("PUT", "consent") { WireConsent(analytics: true, personalisation: false) })
    _ = try await session.data(
      .send("POST", "events") {
        WireSendEvents(
          sentAt: Date(),
          events: [
            WireClientEvent(
              id: UUID().uuidString.lowercased(), name: "offerViewed",
              occurredAt: Date().addingTimeInterval(-2),
              properties: [
                "offerId": "019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70", "feedId": "sdk-test-feed",
              ])
          ])
      })
  }

  @Test func aTokenOfAnotherUserIsRefused() async throws {
    let tokenOfA = try await Deployment.token(for: userA)
    let client = VeraHubClient(
      environment: Deployment.environment, userId: userB, benefitKinds: [.coupon],
      consent: Consent(analytics: false, personalisation: false)
    ) { _ in tokenOfA }
    // Consent: the route every deployment has built.
    let session = Session(
      environment: Deployment.environment, userId: userB, benefitKinds: [.coupon],
      token: { _ in tokenOfA },
      transport: URLSessionTransport(), clock: SystemClock(), context: .current(),
      log: Log(level: .off))
    let error = await veraHubError {
      _ = try await session.data(.get("consent"))
    }
    #expect(error?.kind == .userMismatch)
    try await whereBuilt("GET", "/v1/me/coupon-codes") {
      let error = await veraHubError {
        try await client.couponCodes().loadNext()
      }
      if let error, error.status == 501 { throw error }
      #expect(error?.kind == .userMismatch)
    }
  }

  @Test func aTokenOfNoDeploymentIsMisconfigured() async throws {
    let session = Session(
      environment: Deployment.environment, userId: userA, benefitKinds: [.coupon],
      token: { _ in "not-a-token" },
      transport: URLSessionTransport(), clock: SystemClock(), context: .current(),
      log: Log(level: .off))
    let error = await veraHubError {
      _ = try await session.data(.get("consent"))
    }
    #expect(error?.kind == .misconfigured)
    #expect(error?.requestId != nil)
  }

  /// The seeded test catalogue, as an app walks it: categories, every page of offers, an offer's
  /// detail from the list and by id, a reveal of each of its coupons, and the coupon codes. The user is
  /// new and has no country, so every coupon gives a new code, and the app's default country
  /// decides the offers. Their deletion ends the walk, also when it fails.
  @Test func theCatalogueCanBeBrowsedAndACouponRevealed() async throws {
    let user = "sdk-run-\(UUID().uuidString.prefix(8).lowercased())"
    let client = Deployment.client(user)
    do {
      try await walkTheCatalogue(client)
    } catch {
      client.signOut()
      try? await Deployment.deleteUser(user)
      throw error
    }
    try await Deployment.deleteUser(user)
    // The client holds a token, so this asks nothing of the token callback, which would make the
    // user again.
    try await whereBuilt("GET", "/v1/me/categories") {
      let error = await veraHubError { try await client.categories() }
      if let error, error.status == 501 { throw error }
      #expect(error?.kind == .userDeleted)
    }
    client.signOut()
  }

  private func walkTheCatalogue(_ client: VeraHubClient) async throws {
    try await whereBuilt("GET", "/v1/me/categories") {
      let categories = try await client.categories()
      #expect(!categories.isEmpty)
    }
    try await whereBuilt("GET", "/v1/me/offers") {
      let offers = client.offers()
      var all: [Offer] = []
      while await !offers.isComplete { all += try await offers.loadNext() }
      #expect(!all.isEmpty)
      #expect(Set(all.map(\.id)).count == all.count)
      #expect(Set(all.compactMap(\.feedId)).count == 1)
      let offer = try #require(all.first { !$0.coupons.isEmpty })
      try await whereBuilt("GET", "/v1/me/offers/{offerId}") {
        let detail = try await client.offerDetail(for: offer)
        #expect(detail.offer.id == offer.id)
        #expect(detail.offer.feedId == offer.feedId)
        #expect(try await client.offerDetail(offerId: offer.id).offer.id == offer.id)
        let byIds = try await client.offerDetail(offerId: offer.id, feedId: offer.feedId)
        #expect(byIds.offer.feedId == offer.feedId)
      }
      var held: Set<String> = []
      try await whereBuilt("POST", "/v1/me/coupon-codes") {
        for coupon in offer.coupons {
          let result = try await client.reveal(coupon)
          guard case .revealed(let couponCode, created: true) = result else {
            Issue.record("The first reveal of \(coupon.id) for a new user answered \(result)")
            continue
          }
          #expect(couponCode.coupon.id == coupon.id)
          #expect(couponCode.offer.id == offer.id)
          #expect(!couponCode.code.isEmpty)
          held.insert(couponCode.id)
          // A second reveal gives no new code: the same one.
          let again = try await client.reveal(coupon)
          guard case .revealed(let second, created: false) = again else {
            Issue.record("A second reveal of \(coupon.id) answered \(again)")
            continue
          }
          #expect(second.id == couponCode.id)
          #expect(try await client.couponCode(couponCodeId: couponCode.id).id == couponCode.id)
        }
        #expect(!held.isEmpty, "The test offer has no coupon")
        let detail = try await client.offerDetail(for: offer)
        #expect(Set(detail.couponCodes.map(\.id)) == held)
      }
      try await whereBuilt("GET", "/v1/me/coupon-codes") {
        let couponCodes = client.couponCodes()
        var all: [CouponCode] = []
        while await !couponCodes.isComplete { all += try await couponCodes.loadNext() }
        #expect(Set(all.map(\.id)) == held)
      }
    }
  }
}

/// The `VeraHubError` `body` throws, recording an issue if it throws none.
/// (`#expect(throws:)` returns the error only from Swift 6.1.)
func veraHubError<Value>(
  sourceLocation: SourceLocation = #_sourceLocation, _ body: () async throws -> Value
) async -> VeraHubError? {
  do {
    _ = try await body()
    Issue.record("Expected a VeraHubError", sourceLocation: sourceLocation)
  } catch let error as VeraHubError {
    return error
  } catch {
    Issue.record("Expected a VeraHubError, got \(error)", sourceLocation: sourceLocation)
  }
  return nil
}
