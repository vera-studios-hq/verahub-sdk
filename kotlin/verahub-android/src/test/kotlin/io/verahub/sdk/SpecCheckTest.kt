package io.verahub.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The check the fake API runs on every request: the API refuses what its spec does not define. */
class SpecCheckTest {
  private val spec = Spec.publisher

  @Test
  fun aRequestTheSpecDefinesPasses() {
    assertEquals(
      emptyList(),
      spec.violations(
        "GET",
        "/v1/me/offers",
        mapOf("benefitKinds" to listOf("coupon"), "cursor" to listOf("c-2")),
        null,
      ),
    )
    assertEquals(
      emptyList(),
      spec.violations(
        "PUT",
        "/v1/me/consent",
        emptyMap(),
        """{"analytics":true,"personalisation":false}""",
      ),
    )
  }

  @Test
  fun anUnknownQueryParameterIsAViolation() {
    assertEquals(
      listOf("GET /v1/me/offers/{offerId}: query parameter sort is not in the spec"),
      spec.violations(
        "GET",
        "/v1/me/offers/o-1",
        mapOf("benefitKinds" to listOf("coupon"), "sort" to listOf("new")),
        null,
      ),
    )
  }

  @Test
  fun aMissingRequiredQueryParameterIsAViolation() {
    assertEquals(
      listOf("GET /v1/me/categories: required query parameter benefitKinds is missing"),
      spec.violations("GET", "/v1/me/categories", emptyMap(), null),
    )
  }

  @Test
  fun anUnknownBenefitKindIsAViolation() {
    assertTrue(
      spec
        .violations("GET", "/v1/me/categories", mapOf("benefitKinds" to listOf("voucher")), null)
        .isNotEmpty(),
    )
  }

  @Test
  fun anUnknownOrNullBodyFieldIsAViolation() {
    assertEquals(
      listOf("PUT /v1/me/consent: body.updatedAt is not in the schema"),
      spec.violations(
        "PUT",
        "/v1/me/consent",
        emptyMap(),
        """{"analytics":true,"personalisation":false,"updatedAt":null}""",
      ),
    )
    assertEquals(
      listOf("POST /v1/me/events: body.events[0].extra is not in the schema"),
      spec.violations(
        "POST",
        "/v1/me/events",
        emptyMap(),
        """{"sentAt":"2026-11-29T10:00:00Z","events":[{"id":"e-1","name":"offerViewed","occurredAt":"2026-11-29T09:59:58Z","properties":{"offerId":"o-1"},"extra":1}]}""",
      ),
    )
  }

  @Test
  fun aPathTheSpecDoesNotHaveIsAViolation() {
    assertEquals(
      listOf("GET /v1/me/offers/a/b is not in the spec"),
      spec.violations("GET", "/v1/me/offers/a/b", emptyMap(), null),
    )
  }

  @Test
  fun anEmptyPathParameterIsAViolation() {
    assertEquals(
      listOf("GET /v1/me/offers/ is not in the spec"),
      spec.violations("GET", "/v1/me/offers/", mapOf("benefitKinds" to listOf("coupon")), null),
    )
  }

  @Test
  fun aPathParameterIsCheckedAsTheServerDecodesIt() {
    assertEquals(
      listOf("GET /v1/me/offers/{offerId}: path.offerId is longer than 64"),
      spec.violations(
        "GET",
        "/v1/me/offers/${"a".repeat(65)}",
        mapOf("benefitKinds" to listOf("coupon")),
        null,
      ),
    )
    // 64 characters, each sent as two encoded bytes.
    assertEquals(
      emptyList(),
      spec.violations(
        "GET",
        "/v1/me/offers/${"%C3%A4".repeat(64)}",
        mapOf("benefitKinds" to listOf("coupon")),
        null,
      ),
    )
  }
}
