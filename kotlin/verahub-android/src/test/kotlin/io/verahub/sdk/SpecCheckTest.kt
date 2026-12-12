package io.verahub.sdk

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** The check the fake API runs on every request: the API refuses what its spec does not define. */
class SpecCheckTest {
  private val spec = Spec.publisher
  private val kinds = mapOf("VeraHub-Benefit-Kinds" to "coupon")

  @Test
  fun aRequestTheSpecDefinesPasses() {
    assertEquals(
      emptyList(),
      spec.violations(
        "GET",
        "/v1/me/offers",
        mapOf("cursor" to listOf("c-2")),
        null,
        kinds,
      ),
    )
    assertEquals(
      emptyList(),
      spec.violations(
        "PUT",
        "/v1/me/consent",
        emptyMap(),
        """{"analytics":true,"personalisation":false}""",
        kinds,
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
        mapOf("sort" to listOf("new")),
        null,
        kinds,
      ),
    )
  }

  @Test
  fun aMissingRequiredQueryParameterIsAViolation() {
    // No operation of the publisher spec has a required query parameter; a copy gets one.
    val document = json(File(repositoryRoot, "spec/publisher.json").readText()).jsonObject
    val categories =
      document["paths"]!!.jsonObject["/v1/me/categories"]!!.jsonObject["get"]!!.jsonObject
    val required =
      json("""{"name":"region","in":"query","required":true,"schema":{"type":"string"}}""")
    val withRequired =
      categories.with(
        "parameters" to JsonArray(categories["parameters"]!!.jsonArray + required),
      )
    val changed =
      document.with(
        "paths" to
          document["paths"]!!
            .jsonObject
            .with(
              "/v1/me/categories" to
                document["paths"]!!
                  .jsonObject["/v1/me/categories"]!!
                  .jsonObject
                  .with("get" to withRequired),
            ),
      )
    assertEquals(
      listOf("GET /v1/me/categories: required query parameter region is missing"),
      Spec(changed).violations("GET", "/v1/me/categories", emptyMap(), null, kinds),
    )
  }

  @Test
  fun aMissingRequiredHeaderIsAViolation() {
    assertEquals(
      listOf("GET /v1/me/categories: required header VeraHub-Benefit-Kinds is missing"),
      spec.violations("GET", "/v1/me/categories", emptyMap(), null),
    )
  }

  @Test
  fun anUnknownBenefitKindIsAViolation() {
    assertTrue(
      spec
        .violations(
          "GET",
          "/v1/me/categories",
          emptyMap(),
          null,
          mapOf("VeraHub-Benefit-Kinds" to "voucher"),
        )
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
        kinds,
      ),
    )
    assertEquals(
      listOf("POST /v1/me/events: body.events[0].extra is not in the schema"),
      spec.violations(
        "POST",
        "/v1/me/events",
        emptyMap(),
        """{"sentAt":"2026-11-29T10:00:00Z","events":[{"id":"e-1","name":"offerViewed","occurredAt":"2026-11-29T09:59:58Z","properties":{"offerId":"o-1"},"extra":1}]}""",
        kinds,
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
      spec.violations("GET", "/v1/me/offers/", emptyMap(), null, kinds),
    )
  }

  @Test
  fun aPathParameterIsCheckedAsTheServerDecodesIt() {
    assertEquals(
      listOf("GET /v1/me/offers/{offerId}: path.offerId is longer than 64"),
      spec.violations(
        "GET",
        "/v1/me/offers/${"a".repeat(65)}",
        emptyMap(),
        null,
        kinds,
      ),
    )
    // 64 characters, each sent as two encoded bytes.
    assertEquals(
      emptyList(),
      spec.violations(
        "GET",
        "/v1/me/offers/${"%C3%A4".repeat(64)}",
        emptyMap(),
        null,
        kinds,
      ),
    )
  }
}
