import Foundation
import Testing

/// The check the fake API runs on every request: the API refuses what its spec does not define.
@Suite struct SpecCheckTests {
  private let kinds = ["verahub-benefit-kinds": "coupon"]

  @Test func aRequestTheSpecDefinesPasses() {
    #expect(
      Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/offers",
        query: ["cursor": ["c-2"]], headers: kinds, body: nil
      ).isEmpty)
    #expect(
      Spec.publisher.violations(
        method: "PUT", rawPath: "/v1/me/consent", query: [:], headers: kinds,
        body: Data(#"{"analytics":true,"personalisation":false}"#.utf8)
      ).isEmpty)
  }

  @Test func anUnknownQueryParameterIsAViolation() {
    #expect(
      Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/offers/o-1",
        query: ["sort": ["new"]], headers: kinds, body: nil
      ) == ["GET /v1/me/offers/{offerId}: query parameter sort is not in the spec"])
  }

  @Test func aMissingRequiredHeaderIsAViolation() {
    #expect(
      Spec.publisher.violations(method: "GET", rawPath: "/v1/me/categories", query: [:], body: nil)
        == ["GET /v1/me/categories: required header VeraHub-Benefit-Kinds is missing"])
  }

  @Test func anUnknownBenefitKindIsAViolation() {
    #expect(
      !Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/categories", query: [:],
        headers: ["VeraHub-Benefit-Kinds": "voucher"], body: nil
      ).isEmpty)
  }

  @Test func anUnknownOrNullBodyFieldIsAViolation() {
    #expect(
      Spec.publisher.violations(
        method: "PUT", rawPath: "/v1/me/consent", query: [:], headers: kinds,
        body: Data(#"{"analytics":true,"personalisation":false,"updatedAt":null}"#.utf8)
      ) == ["PUT /v1/me/consent: body.updatedAt is not in the schema"])
    #expect(
      Spec.publisher.violations(
        method: "POST", rawPath: "/v1/me/events", query: [:], headers: kinds,
        body: Data(
          #"{"sentAt":"2026-11-29T10:00:00Z","events":[{"id":"e-1","name":"offerViewed","occurredAt":"2026-11-29T09:59:58Z","properties":{"offerId":"o-1"},"extra":1}]}"#
            .utf8)
      ) == ["POST /v1/me/events: body.events[0].extra is not in the schema"])
  }

  @Test func aPathTheSpecDoesNotHaveIsAViolation() {
    #expect(
      Spec.publisher.violations(method: "GET", rawPath: "/v1/me/offers/a/b", query: [:], body: nil)
        == ["GET /v1/me/offers/a/b is not in the spec"])
  }

  @Test func anEmptyPathParameterIsAViolation() {
    #expect(
      Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/offers/", query: [:], headers: kinds, body: nil)
        == ["GET /v1/me/offers/ is not in the spec"])
  }

  @Test func aPathParameterIsCheckedAsTheServerDecodesIt() {
    let long = String(repeating: "a", count: 65)
    #expect(
      Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/offers/\(long)", query: [:], headers: kinds,
        body: nil)
        == ["GET /v1/me/offers/{offerId}: path.offerId is longer than 64"])
    // 64 characters, each sent as three encoded bytes.
    let encoded = String(repeating: "%C3%A4", count: 64)
    #expect(
      Spec.publisher.violations(
        method: "GET", rawPath: "/v1/me/offers/\(encoded)", query: [:], headers: kinds,
        body: nil
      ).isEmpty)
  }
}
