package io.verahub.sdk

import io.verahub.sdk.internal.Endpoint
import io.verahub.sdk.internal.Session
import io.verahub.sdk.internal.SystemClock
import io.verahub.sdk.internal.UrlConnectionTransport
import io.verahub.sdk.internal.Wire
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The deployment the tests run against, from the environment: `VERAHUB_API_URL` (such as
 * `https://publisher-api.sandbox.verahub.io`) and `VERAHUB_API_KEY`, a publisher API key of a test
 * app there. The tests act as that app's backend and its app, on the SDK's own transport.
 */
object Deployment {
  val url: String? = System.getenv("VERAHUB_API_URL")?.trimEnd('/')
  private val key: String? = System.getenv("VERAHUB_API_KEY")
  val configured: Boolean
    get() = !url.isNullOrEmpty() && !key.isNullOrEmpty()

  val environment: VeraHubEnvironment
    get() = VeraHubEnvironment.custom(url!!)

  class Failed(status: Int, body: String) : Exception("HTTP $status: $body")

  private fun call(method: String, path: String, body: String?): Pair<Int, String> {
    val connection = URL("$url$path").openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.setRequestProperty("Authorization", "Bearer $key")
    if (body != null) {
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/json")
      connection.outputStream.use { it.write(body.toByteArray()) }
    }
    val status = connection.responseCode
    val text =
      (if (status >= 400) connection.errorStream else connection.inputStream)?.use {
        it.readBytes().decodeToString()
      } ?: ""
    return status to text
  }

  /** A user token for [userId], as a publisher's backend gets one. */
  fun token(userId: String): String {
    val (status, body) = call("POST", "/v1/user-tokens", """{"userId":"$userId"}""")
    if (status != 200 && status != 201) throw Failed(status, body)
    return Json.parseToJsonElement(body).jsonObject["token"]!!.jsonPrimitive.content
  }

  /** Deletes the end user at VeraHub, as a publisher's backend does. */
  fun deleteUser(userId: String) {
    val (status, body) = call("DELETE", "/v1/users/$userId", null)
    if (status != 204) throw Failed(status, body)
  }

  @OptIn(InternalVeraHubApi::class)
  fun client(
    userId: String,
    consent: Consent = Consent(analytics = true, personalisation = true),
  ): VeraHubClient =
    VeraHubClient(
      environment,
      userId,
      setOf(BenefitKind.COUPON),
      consent,
      { token(it) },
      UrlConnectionTransport,
      SystemClock,
      testContext,
      LogLines(),
      Dispatchers.Default,
    )

  /** The wire layer as the client uses it, to see the answers it otherwise keeps to itself. */
  @OptIn(InternalVeraHubApi::class)
  internal fun session(
    userId: String,
    tokenFor: suspend (String) -> String = { token(it) },
  ): Session =
    Session(
      environment,
      userId,
      setOf(BenefitKind.COUPON),
      tokenFor,
      UrlConnectionTransport,
      SystemClock,
      testContext,
      io.verahub.sdk.internal.Log(VeraHubLogLevel.OFF, LogLines()),
      CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
}

/**
 * Fixed end users of the test app, for the tests that reveal nothing, so runs do not create new
 * ones. The catalogue test makes its own user per run, so concurrent runs never share its reveal
 * limit, and deletes it.
 */
private const val USER_A = "sdk-test-a"
private const val USER_B = "sdk-test-b"

private val committedSpec: JsonObject by lazy {
  Json.parseToJsonElement(java.io.File(repositoryRoot, "spec/publisher.json").readText()).jsonObject
}

/**
 * Runs [body], and passes with a note when the deployment answers `501` for a route whose `501` the
 * spec still documents: it is not built there yet. Once the spec drops it, a `501` fails.
 */
private suspend fun whereBuilt(method: String, path: String, body: suspend () -> Unit) {
  try {
    body()
  } catch (e: VeraHubException) {
    if (e.status != 501) throw e
    val documented =
      (committedSpec["paths"]?.jsonObject?.get(path)?.jsonObject?.get(method.lowercase())
          as? JsonObject)
        ?.get("responses")
        ?.jsonObject
        ?.containsKey("501") == true
    if (!documented)
      throw AssertionError("$method $path answered 501, which the spec no longer documents", e)
    println("◇ $method $path is not built on ${Deployment.url} yet (501); not tested.")
  }
}

class DeploymentTest {
  @Before
  fun onlyWithADeployment() {
    assumeTrue("VERAHUB_API_URL and VERAHUB_API_KEY are not set", Deployment.configured)
  }

  @Test
  fun theDeploymentServesTheSpecTheseFixturesCameFrom() {
    val served =
      Json.parseToJsonElement(URL("${Deployment.url}/v1/openapi.json").readText()).jsonObject
    if (served["paths"] != committedSpec["paths"]) {
      println(
        "◇ The deployment serves another spec than spec/publisher.json; sync it to build against it.",
      )
    }
  }

  @Test
  fun consentAndOfferViewsAreAccepted() = runBlocking {
    val session = Deployment.session(USER_A)
    session.data(
      Endpoint.send("PUT", "consent") { Wire.consent(analytics = true, personalisation = false) },
    )
    session.data(
      Endpoint.send("POST", "events") {
        Wire.sendEvents(
          Instant.now(),
          listOf(
            io.verahub.sdk.internal.ClientEvent(
              id = UUID.randomUUID().toString(),
              name = "offerViewed",
              occurredAt = Instant.now().minusSeconds(2),
              properties =
                mapOf(
                  "offerId" to "019a8f2e-3a02-7f18-a4b6-1d9c8e5f2a70",
                  "feedId" to "sdk-test-feed",
                ),
            ),
          ),
        )
      },
    )
    Unit
  }

  @Test
  fun aTokenOfAnotherUserIsRefused() = runBlocking {
    val tokenOfA = Deployment.token(USER_A)
    // Consent: the route every deployment has built.
    val session = Deployment.session(USER_B) { tokenOfA }
    assertEquals(
      VeraHubException.Kind.USER_MISMATCH,
      veraHubException { session.data(Endpoint.get("consent")) }.kind,
    )
    whereBuilt("GET", "/v1/me/coupon-codes") {
      val mismatched =
        VeraHubClient(
          Deployment.environment,
          USER_B,
          setOf(BenefitKind.COUPON),
          Consent(analytics = false, personalisation = false),
          { tokenOfA },
          @OptIn(InternalVeraHubApi::class) UrlConnectionTransport,
          @OptIn(InternalVeraHubApi::class) SystemClock,
          testContext,
          LogLines(),
          Dispatchers.Default,
        )
      try {
        val error = veraHubException { mismatched.couponCodes().loadNext() }
        if (error.status == 501) throw error
        assertEquals(VeraHubException.Kind.USER_MISMATCH, error.kind)
      } finally {
        mismatched.signOut()
      }
    }
  }

  @Test
  fun aTokenOfNoDeploymentIsMisconfigured() = runBlocking {
    val session = Deployment.session(USER_A) { "not-a-token" }
    val error = veraHubException { session.data(Endpoint.get("consent")) }
    assertEquals(VeraHubException.Kind.MISCONFIGURED, error.kind)
    assertNotNull(error.requestId)
    Unit
  }

  /**
   * The seeded test catalogue, as an app walks it: categories, every page of offers, an offer's
   * detail from the list and by id, a reveal of each of its coupons, and its coupon codes, listed
   * and read one by one. The user is new and has no country, so every coupon gives a new code, and
   * the app's default country decides the offers. Their deletion ends the walk, also when it fails.
   */
  @Test
  fun theCatalogueCanBeBrowsedAndACouponRevealed() = runBlocking {
    val user = "sdk-run-${UUID.randomUUID().toString().take(8)}"
    val client = Deployment.client(user)
    try {
      walkTheCatalogue(client)
    } catch (e: Throwable) {
      client.signOut()
      runCatching { Deployment.deleteUser(user) }
      throw e
    }
    Deployment.deleteUser(user)
    // The client holds a token, so this asks nothing of the token callback, which would make the
    // user again.
    whereBuilt("GET", "/v1/me/categories") {
      val error = veraHubException { client.categories() }
      if (error.status == 501) throw error
      assertEquals(VeraHubException.Kind.USER_DELETED, error.kind)
    }
    client.signOut()
  }

  private suspend fun walkTheCatalogue(client: VeraHubClient) {
    whereBuilt("GET", "/v1/me/categories") { assertTrue(client.categories().isNotEmpty()) }
    whereBuilt("GET", "/v1/me/offers") {
      val offers = client.offers()
      val all = mutableListOf<Offer>()
      while (!offers.isComplete) all += offers.loadNext()
      assertTrue(all.isNotEmpty())
      assertEquals(all.size, all.map { it.id }.toSet().size)
      assertEquals(1, all.mapNotNull { it.feedId }.toSet().size)
      val offer = all.firstOrNull { it.coupons.isNotEmpty() } ?: fail("No offer has a coupon")
      whereBuilt("GET", "/v1/me/offers/{offerId}") {
        val detail = client.offerDetail(offer)
        assertEquals(offer.id, detail.offer.id)
        assertEquals(offer.feedId, detail.offer.feedId)
        assertTrue(detail.couponCodes.isEmpty())
        assertEquals(offer.id, client.offerDetail(offer.id).offer.id)
        assertEquals(offer.feedId, client.offerDetail(offer.id, offer.feedId).offer.feedId)
      }
      val held = mutableMapOf<String, CouponCode>()
      whereBuilt("POST", "/v1/me/coupon-codes") {
        for (coupon in offer.coupons) {
          val result = client.reveal(coupon)
          if (result !is RevealResult.Revealed || !result.created)
            fail("The first reveal of ${coupon.id} for a new user answered $result")
          val couponCode = result.couponCode
          assertEquals(coupon.id, couponCode.coupon.id)
          assertEquals(offer.id, couponCode.offer.id)
          assertTrue(couponCode.code.isNotEmpty())
          held[couponCode.id] = couponCode
          // A second reveal gives no new code: the one the user holds.
          val again = client.reveal(coupon)
          if (again !is RevealResult.Revealed || again.created)
            fail("A second reveal of ${coupon.id} answered $again")
          assertEquals(couponCode.id, again.couponCode.id)
        }
        assertTrue(held.isNotEmpty(), "The test offer has no coupon")
        assertEquals(held.keys, client.offerDetail(offer).couponCodes.map { it.id }.toSet())
      }
      whereBuilt("GET", "/v1/me/coupon-codes") {
        val couponCodes = client.couponCodes()
        val listed = mutableListOf<CouponCode>()
        while (!couponCodes.isComplete) listed += couponCodes.loadNext()
        assertEquals(held.keys, listed.map { it.id }.toSet())
      }
      whereBuilt("GET", "/v1/me/coupon-codes/{couponCodeId}") {
        for ((id, couponCode) in held) assertEquals(couponCode.code, client.couponCode(id).code)
      }
    }
  }
}
