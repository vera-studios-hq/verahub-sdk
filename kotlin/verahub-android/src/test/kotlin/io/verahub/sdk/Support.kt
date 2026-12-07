@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.verahub.sdk

import io.verahub.sdk.internal.ClientContext
import io.verahub.sdk.internal.HttpRequest
import io.verahub.sdk.internal.HttpResponse
import io.verahub.sdk.internal.IsoDate
import io.verahub.sdk.internal.LogSink
import io.verahub.sdk.internal.SdkClock
import io.verahub.sdk.internal.Transport
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before

/** The shared fixture at `fixtures/<name>.json`. */
fun fixture(name: String): String = File(repositoryRoot, "fixtures/$name.json").readText()

fun json(text: String): JsonElement = Json.parseToJsonElement(text)

fun fixtureObject(name: String): JsonObject = json(fixture(name)).jsonObject

fun JsonObject.with(vararg changes: Pair<String, JsonElement?>): JsonObject =
  JsonObject(
    toMutableMap().apply {
      for ((key, value) in changes) if (value == null) remove(key) else put(key, value)
    },
  )

fun date(text: String): Instant = IsoDate.parse(text)!!

/** A request as the fake API received it. */
class Received(
  val method: String,
  val path: String,
  /** The path as sent, percent-encoding included. */
  val rawPath: String,
  val query: Map<String, List<String>>,
  private val headers: Map<String, String>,
  val body: String?,
) {
  fun header(name: String): String? =
    headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

  val token: String?
    get() = header("Authorization")?.removePrefix("Bearer ")

  val bodyJson: JsonObject
    get() = json(body ?: "{}").jsonObject
}

/** An answer of the fake API. */
class Answer(val status: Int, val body: String, val headers: Map<String, String> = emptyMap()) {
  companion object {
    fun ok(fixtureName: String) = Answer(200, fixture(fixtureName))

    fun okJson(json: String) = Answer(200, json)

    val noContent = Answer(204, "")

    /** The problem fixture of [code], at its status. */
    fun problem(code: String, headers: Map<String, String> = emptyMap()): Answer {
      val body = fixture("problems/$code")
      return Answer(
        json(body).jsonObject["status"]!!.let { (it as JsonPrimitive).intOrNull!! },
        body,
        headers,
      )
    }
  }
}

/**
 * The publisher API at its boundary: it checks every request against the spec, records it, and
 * answers through its handlers, by default consent and events with success and everything else with
 * `501`. Requests the spec refuses fail the test that sent them, in [ApiTest].
 */
@OptIn(InternalVeraHubApi::class)
class FakeApi : Transport {
  private val lock = Any()
  private val all = mutableListOf<Received>()
  private var handler: suspend (Received) -> Answer = { request ->
    when (request.method to request.path) {
      "PUT" to "/v1/me/consent" -> Answer.ok("responses/replaceConsent.200")
      "POST" to "/v1/me/events" -> Answer.noContent
      else -> Answer(501, "")
    }
  }

  init {
    ApiTest.apis += this
  }

  val violations = mutableListOf<String>()

  val received: List<Received>
    get() = synchronized(lock) { all.toList() }

  fun received(method: String, path: String): List<Received> = received.filter {
    it.method == method && it.path == path
  }

  /** Answers `method path` with [answer], and everything else as before. */
  fun on(method: String, path: String, answer: suspend (Received) -> Answer) {
    synchronized(lock) {
      val previous = handler
      handler = { request ->
        if (request.method == method && request.path == path) answer(request) else previous(request)
      }
    }
  }

  fun on(method: String, path: String, answer: Answer) = on(method, path) { answer }

  override suspend fun send(request: HttpRequest): HttpResponse {
    val uri = URI(request.url)
    val query = linkedMapOf<String, MutableList<String>>()
    uri.rawQuery?.split("&")?.forEach { pair ->
      val (name, value) = pair.split("=", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
      query.getOrPut(decode(name)) { mutableListOf() }.add(decode(value))
    }
    val body = request.body?.toString(Charsets.UTF_8)
    val received = Received(request.method, uri.path, uri.rawPath, query, request.headers, body)
    // The API refuses what its spec does not define, so a test that sends it fails.
    val found =
      Spec.publisher.violations(received.method, received.rawPath, query, body, request.headers)
    val handler =
      synchronized(lock) {
        violations += found
        all += received
        handler
      }
    val answer = handler(received)
    val headers = answer.headers.toMutableMap()
    headers.putIfAbsent("X-Request-Id", "req-${this.received.size}")
    return HttpResponse(answer.status, headers, answer.body.toByteArray())
  }

  private fun decode(text: String) = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
}

/** Fails a test whose client sent a request the spec refuses. */
abstract class ApiTest {
  companion object {
    val apis = mutableListOf<FakeApi>()
  }

  @Before
  fun forgetApis() {
    apis.clear()
  }

  @After
  fun noRequestBreaksTheSpec() {
    val violations = apis.flatMap { it.violations }
    assertEquals(emptyList(), violations, "Requests break the spec")
  }
}

/** The test's virtual time, as the client sees it. */
@OptIn(InternalVeraHubApi::class)
class TestClock(private val scheduler: TestCoroutineScheduler) : SdkClock {
  constructor(scope: TestScope) : this(scope.testScheduler)

  private val start: Instant = Instant.ofEpochSecond(1_795_000_000)
  @Volatile private var skipped = 0L

  override fun now(): Instant = start.plusMillis(scheduler.currentTime + skipped)

  /** Moves the time on without running what is due meanwhile, as while the device sleeps. */
  fun skip(seconds: Double) {
    skipped += (seconds * 1000).toLong()
  }

  override suspend fun sleep(seconds: Double) {
    delay((seconds.coerceAtLeast(0.0) * 1000).toLong())
  }
}

/** Moves the test's virtual time on, running everything due. */
fun TestScope.pass(seconds: Double) {
  testScheduler.advanceTimeBy((seconds * 1000).toLong())
  testScheduler.runCurrent()
}

/** Lets the client's own coroutines run, without moving time on. */
fun TestScope.settle() = testScheduler.runCurrent()

/** Counts calls of a token callback and answers with the tokens it is given, in turn. */
class TokenCallback(vararg tokens: String) {
  private val tokens = tokens.toMutableList()
  var calls = 0
    private set

  val callback: suspend (String) -> String = {
    synchronized(this) {
      calls += 1
      if (this.tokens.size > 1) this.tokens.removeAt(0) else this.tokens[0]
    }
  }
}

/** The log lines a client wrote. */
internal class LogLines : LogSink {
  val lines = mutableListOf<String>()

  override fun write(level: VeraHubLogLevel, text: String) {
    synchronized(lines) { lines += text }
  }
}

internal val testContext =
  ClientContext(os = "android/15", app = "1.2.3", build = "45", device = "Google Pixel 9")

/** The clients the running test made, signed out when it ends. */
internal val clients = mutableListOf<VeraHubClient>()

/**
 * [runTest] for tests that make clients: each is signed out at the end, also when an assertion
 * failed, so its periodic send does not keep the test's scheduler busy.
 */
fun runClientTest(body: suspend TestScope.() -> Unit) = runTest {
  try {
    body()
  } finally {
    clients.forEach { it.signOut() }
    clients.clear()
  }
}

internal fun TestScope.makeClient(
  api: FakeApi,
  userId: String = "u-1",
  benefitKinds: Set<BenefitKind> = setOf(BenefitKind.COUPON),
  consent: Consent = Consent(analytics = true, personalisation = true),
  token: TokenCallback = TokenCallback("t-1"),
  log: LogSink = LogLines(),
  context: ClientContext = testContext,
  clock: TestClock = TestClock(this),
  tokenCallback: (suspend (String) -> String)? = null,
): VeraHubClient =
  VeraHubClient(
      VeraHubEnvironment.custom("https://publisher-api.invalid"),
      userId,
      benefitKinds,
      consent,
      tokenCallback ?: token.callback,
      api,
      clock,
      context,
      log,
      StandardTestDispatcher(testScheduler),
    )
    .also { clients += it }

/** The [VeraHubException] [body] throws, failing the test if it throws none. */
suspend fun veraHubException(body: suspend () -> Any?): VeraHubException {
  try {
    body()
  } catch (e: VeraHubException) {
    return e
  }
  fail("Expected a VeraHubException")
}

/** A list fixture without its `nextCursor`, as the last page. */
fun lastPage(name: String): String = fixtureObject(name).with("nextCursor" to null).toString()

/** An offer list page of copies of the fixture's offer. */
fun page(offerIds: List<String>, feedId: String, next: String?): String {
  val offer = fixtureObject("responses/listOffers.200")["items"]!!.jsonArray[0].jsonObject
  return JsonObject(
      buildMap {
        put("items", JsonArray(offerIds.map { offer.with("id" to JsonPrimitive(it)) }))
        put("feedId", JsonPrimitive(feedId))
        if (next != null) put("nextCursor", JsonPrimitive(next))
      },
    )
    .toString()
}
