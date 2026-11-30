package io.verahub.sdk.internal

import io.verahub.sdk.BenefitKind
import io.verahub.sdk.VeraHubEnvironment
import io.verahub.sdk.VeraHubException
import io.verahub.sdk.VeraHubException.Kind
import java.io.IOException
import java.net.ConnectException
import java.net.HttpRetryException
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

/** One request of the publisher API, below `/v1/me` of the environment's address. */
internal class Endpoint(
  val method: String,
  val path: List<String>,
  val query: List<Pair<String, String>> = emptyList(),
  /** The JSON body, written anew for each attempt, so a time in it is the attempt's. */
  val body: (() -> String)? = null,
  /** Asked before each attempt; when it says no, the request is abandoned with [Abandoned]. */
  val precondition: (() -> Boolean)? = null,
) {
  /** This request, sent only while [condition] holds at each attempt. */
  fun onlyIf(condition: () -> Boolean): Endpoint = Endpoint(method, path, query, body, condition)

  companion object {
    fun get(vararg path: String, query: List<Pair<String, String>> = emptyList()): Endpoint =
      Endpoint("GET", path.toList(), query)

    fun send(method: String, vararg path: String, body: () -> String): Endpoint =
      Endpoint(method, path.toList(), body = body)

    fun post(vararg path: String): Endpoint = Endpoint("POST", path.toList())

    /**
     * The benefit kinds this SDK version can show; every request that returns benefits names them.
     */
    val benefitKinds: List<Pair<String, String>>
      get() = BenefitKind.supported.map { "benefitKinds" to it.rawValue }

    /** The page sizes the API's lists take. */
    val pageSizes: IntRange = 1..100

    /** `limit` for a chosen page size, kept in [pageSizes]; none without one. */
    fun limit(pageSize: Int?): List<Pair<String, String>> =
      if (pageSize == null) emptyList()
      else listOf("limit" to pageSize.coerceIn(pageSizes).toString())
  }
}

/**
 * Thrown when a request is not sent, or not sent again, because its precondition no longer holds or
 * the client was signed out. It is neither a failure nor a problem of the API.
 */
internal class Abandoned : Exception()

/** A problem the API answered with, after the session's retries. */
internal class Problem(
  val status: Int,
  val code: String?,
  val detail: String?,
  val requestId: String?,
  val nextRevealAt: Instant?,
  /** Whole seconds. */
  val retryAfter: Long?,
) : Exception("HTTP $status ${code ?: ""}")

/** A request's outcome: its body, or why there is none. */
private sealed class Sent {
  class Success(val body: String) : Sent()

  class Failure(val error: Throwable) : Sent()
}

/**
 * Sends requests for one end user: the token, the two VeraHub headers, retries of transient
 * failures, one refresh after `user-token-expired`, and the problems the API answers with.
 */
internal class Session(
  environment: VeraHubEnvironment,
  val userId: String,
  token: suspend (userId: String) -> String,
  private val transport: Transport,
  val clock: SdkClock,
  private val context: ClientContext,
  val log: Log,
  scope: CoroutineScope,
) {
  private val baseUrl = environment.baseUrl
  private val tokens = TokenProvider(userId, token, scope)
  private val ended = AtomicBoolean(false)

  val isEnded: Boolean
    get() = ended.get()

  /** Refuses every request from now on, also those still waiting for their answer. */
  fun end() {
    ended.set(true)
    tokens.dropAll()
  }

  /** The answer's JSON object, or the [VeraHubException] for a problem. */
  suspend fun json(endpoint: Endpoint): JsonObject = decoded(data(endpoint), endpoint)

  /**
   * The answer's JSON object, or the problem the API answered with, for a call that handles some
   * problems itself; other failures throw a [VeraHubException].
   */
  suspend fun jsonOrProblem(endpoint: Endpoint): Result<JsonObject> =
    try {
      Result.success(decoded(dataOrProblem(endpoint), endpoint))
    } catch (problem: Problem) {
      Result.failure(problem)
    }

  /** The answer's body, or the [VeraHubException] for a problem. */
  suspend fun data(endpoint: Endpoint): String =
    try {
      dataOrProblem(endpoint)
    } catch (problem: Problem) {
      throw error(problem)
    }

  /** Reads an answer with [read], turning a shape this SDK does not know into [Kind.UNEXPECTED]. */
  fun <T> read(endpoint: Endpoint, json: JsonObject, read: (JsonObject) -> T): T =
    try {
      read(json)
    } catch (e: WireException) {
      throw unreadable(endpoint, e)
    }

  private fun decoded(body: String, endpoint: Endpoint): JsonObject =
    try {
      JsonRead.obj(JsonRead.parse(body), "the answer")
    } catch (e: WireException) {
      throw unreadable(endpoint, e)
    }

  private fun unreadable(endpoint: Endpoint, e: WireException): VeraHubException {
    log.error { "${logName(endpoint)}: cannot read the answer: ${e.message}" }
    return VeraHubException(
      Kind.UNEXPECTED,
      "VeraHub's answer does not match what this SDK version expects: ${e.message}.",
    )
  }

  /**
   * The answer's body; throws a [Problem] the API answered with, a [VeraHubException], or
   * [Abandoned].
   */
  suspend fun dataOrProblem(endpoint: Endpoint): String {
    if (!isValidUserId(userId)) {
      throw VeraHubException(
        Kind.MISCONFIGURED,
        "The userId must be 1 to 128 letters, digits, '.', '_', '~', or '-', starting with a letter or digit.",
      )
    }
    checkNotEnded()
    var token = token { tokens.current() }
    var result = send(endpoint, token)
    if ((result as? Sent.Failure)?.error.let { it is Problem && it.code == "user-token-expired" }) {
      log.info { "The user token expired; asking the token callback for a new one." }
      checkNotEnded()
      val stale = token
      token = token { tokens.refresh(stale) }
      result = send(endpoint, token)
    }
    // A signed-out client shows nothing, also when its answer arrives later.
    checkNotEnded()
    when (result) {
      is Sent.Success -> return result.body
      is Sent.Failure -> {
        val error = result.error
        if (error is Problem && error.code in refusedTokenCodes) tokens.drop(token)
        throw error
      }
    }
  }

  /**
   * A token from [get]. A callback call that signing out cancelled fails the request as signed out,
   * not as a cancellation of the caller.
   */
  private suspend fun token(get: suspend () -> String): String {
    val token =
      try {
        get()
      } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        checkNotEnded()
        throw e
      }
    if (token.isEmpty() || !token.all { it in ' '..'~' }) {
      tokens.drop(token)
      throw VeraHubException(
        Kind.MISCONFIGURED,
        "The token callback returned a value that cannot be a user token; return the token field of POST /v1/user-tokens unaltered.",
        badToken = true,
      )
    }
    return token
  }

  private fun checkNotEnded() {
    if (isEnded) {
      throw VeraHubException(
        Kind.SIGNED_OUT,
        "This client was signed out; create a new one for the user.",
      )
    }
  }

  private suspend fun send(endpoint: Endpoint, token: String): Sent {
    val headers = buildMap {
      put("Accept", "application/json")
      if (endpoint.body != null) put("Content-Type", "application/json")
      put("Authorization", "Bearer $token")
      put("VeraHub-Expected-User", userId)
      put("VeraHub-Client", context.header())
    }
    val url = url(endpoint)
    val name = logName(endpoint)

    var attempt = 1
    while (true) {
      if (isEnded || endpoint.precondition?.invoke() == false) {
        log.debug { "$name: not sent; it no longer applies." }
        return Sent.Failure(Abandoned())
      }
      val wait: Double =
        try {
          val body = endpoint.body?.invoke()?.toByteArray(Charsets.UTF_8)
          val response = transport.send(HttpRequest(endpoint.method, url, headers, body))
          val requestId = response.header("X-Request-Id")
          if (response.status in 200..299) {
            log.info { "$name: ${response.status} [request ${requestId ?: "-"}]" }
            return Sent.Success(response.body.toString(Charsets.UTF_8))
          }
          val problem = problem(response)
          log.info {
            "$name: ${problem.status} ${problem.code ?: ""} [request ${problem.requestId ?: "-"}]"
          }
          if (problem.status !in transientStatuses || attempt >= ATTEMPTS)
            return Sent.Failure(problem)
          val retryAfter = problem.retryAfter
          if (retryAfter != null && retryAfter > LONGEST_WAIT) return Sent.Failure(problem)
          retryAfter?.toDouble() ?: backoff(attempt)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          log.info { "$name: ${e.javaClass.simpleName}" }
          if (e !is IOException || !isRetryable(e) || attempt >= ATTEMPTS) {
            return Sent.Failure(connectionError(e))
          }
          backoff(attempt)
        }
      clock.sleep(wait)
      attempt += 1
    }
  }

  private fun url(endpoint: Endpoint): String {
    val text = StringBuilder(baseUrl).append(apiPath(endpoint))
    endpoint.query.forEachIndexed { index, (name, value) ->
      text.append(if (index == 0) '?' else '&')
      text
        .append(percentEncode(name, UNRESERVED))
        .append('=')
        .append(percentEncode(value, UNRESERVED))
    }
    return text.toString()
  }

  /** The error a call throws for a problem it does not handle itself. */
  fun error(problem: Problem): VeraHubException {
    fun make(kind: Kind, message: String) =
      VeraHubException(
        kind,
        message,
        requestId = problem.requestId,
        status = problem.status,
        problemCode = problem.code,
        retryAfter = problem.retryAfter?.seconds,
      )
    return when {
      problem.code == "user-token-expired" ->
        make(
          Kind.MISCONFIGURED,
          "The token callback returned an expired token; it must return a fresh one.",
        )
      problem.code == "user-token-invalid" ->
        make(
          Kind.MISCONFIGURED,
          "VeraHub refused the user token. Tokens must come from POST /v1/user-tokens of the client's environment.",
        )
      problem.code == "user-not-found" ->
        make(Kind.USER_DELETED, "The user no longer exists at VeraHub: your backend deleted them.")
      problem.code == "user-mismatch" ->
        make(
          Kind.USER_MISMATCH,
          "The token callback returned a token of another user than $userId; nothing was shown.",
        )
      problem.code == "sdk-unsupported" ->
        make(Kind.SDK_UNSUPPORTED, "This SDK version is no longer served; update the VeraHub SDK.")
      problem.code == "offer-not-found" || problem.code == "benefit-not-found" ->
        make(Kind.OFFER_NOT_FOUND, "The offer or benefit is no longer listed for the user.")
      problem.status == 429 ->
        make(
          Kind.RATE_LIMITED,
          "VeraHub is limiting requests: ${problem.detail ?: "too many requests"}. Try again later.",
        )
      problem.status >= 500 ->
        make(Kind.SERVICE_UNAVAILABLE, "VeraHub cannot answer right now; try again later.")
      else ->
        make(
          Kind.UNEXPECTED,
          "VeraHub answered ${problem.status}${problem.code?.let { " $it" } ?: ""}: ${problem.detail ?: "no detail"}.",
        )
    }
  }

  companion object {
    /** Attempts per request when the API or the connection fails in a way that can pass. */
    const val ATTEMPTS = 3

    /**
     * The longest `Retry-After`, in seconds, the session waits for itself; a longer one fails the
     * request.
     */
    const val LONGEST_WAIT = 10L

    /** The longest `Retry-After` an error names; a longer one is taken as this. */
    const val LONGEST_RETRY_AFTER = 86_400L

    private val transientStatuses = setOf(429, 500, 502, 503, 504)
    private val refusedTokenCodes =
      setOf("user-token-expired", "user-token-invalid", "user-mismatch")

    fun backoff(attempt: Int): Double = if (attempt == 1) 0.5 else 1.5

    /**
     * An offer or benefit id as a request names it: 1 to 64 characters and not `.` or `..`, so an
     * id from a deep link reaches no other route. Any other is an offer that is not listed.
     */
    fun pathId(id: String): String {
      val length = id.codePointCount(0, id.length)
      if (length !in 1..64 || id == "." || id == "..") {
        val shown = if (length > 64) id.substring(0, id.offsetByCodePoints(0, 64)) else id
        throw VeraHubException(Kind.OFFER_NOT_FOUND, "No offer or benefit has the id \"$shown\".")
      }
      return id
    }

    fun isValidUserId(userId: String): Boolean {
      if (userId.length !in 1..128) return false
      fun isAlphanumeric(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
      return isAlphanumeric(userId[0]) && userId.all { isAlphanumeric(it) || it in ".-_~" }
    }

    private fun problem(response: HttpResponse): Problem {
      val fields = problemFields(response.body.toString(Charsets.UTF_8))
      return Problem(
        status = response.status,
        code = fields?.lenientString("code"),
        detail = fields?.lenientString("detail"),
        requestId = fields?.lenientString("requestId") ?: response.header("X-Request-Id"),
        nextRevealAt = fields?.lenientString("nextRevealAt")?.let(IsoDate::parse),
        retryAfter = response.header("Retry-After")?.let(::retryAfter),
      )
    }

    /**
     * `Retry-After` in whole seconds, as the spec declares it, at most a day; any other form is
     * ignored.
     */
    private fun retryAfter(value: String): Long? =
      value.trim(' ', '\t').toULongOrNull()?.let {
        minOf(it, LONGEST_RETRY_AFTER.toULong()).toLong()
      }

    /**
     * A failure no attempt can pass that is not a lost connection: a certificate the device does
     * not trust, an address that is no URL, a scheme the app's network policy refuses (cleartext),
     * or an HTTP exchange the transport cannot complete.
     */
    private fun isSetupFailure(e: IOException): Boolean =
      e is SSLHandshakeException ||
        e is SSLPeerUnverifiedException ||
        e is MalformedURLException ||
        e is UnknownServiceException ||
        e is ProtocolException ||
        e is HttpRetryException

    /**
     * A failure of the connection another attempt can pass, such as a timeout or a connection lost
     * mid-answer; not one that means the host cannot be reached at all.
     */
    private fun isRetryable(e: IOException): Boolean =
      !isSetupFailure(e) &&
        e !is UnknownHostException &&
        e !is ConnectException &&
        e !is NoRouteToHostException

    private fun connectionError(e: Exception): VeraHubException =
      if (e is IOException && !isSetupFailure(e)) {
        VeraHubException(Kind.NO_CONNECTION, "VeraHub cannot be reached: $e", cause = e)
      } else {
        VeraHubException(Kind.UNEXPECTED, "The request failed: ${e.javaClass.name}", cause = e)
      }

    /** RFC 3986 unreserved characters. */
    private const val UNRESERVED =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    /** The characters a path segment keeps unencoded (RFC 3986 `pchar` without `%` and `;`). */
    private const val SEGMENT_CHARACTERS = "$UNRESERVED!$&'()*+,=:@"

    /** The request's API path, `/v1/me/…`, with each segment encoded as it is sent. */
    private fun apiPath(endpoint: Endpoint): String {
      val text = StringBuilder("/v1/me")
      // Each segment is one path segment: a `/`, `?`, or `%` in an id is encoded, never a
      // separator.
      for (segment in endpoint.path) text
        .append('/')
        .append(percentEncode(segment, SEGMENT_CHARACTERS))
      return text.toString()
    }

    /** How the log names a request: its method and API path, never its query. */
    fun logName(endpoint: Endpoint): String = "${endpoint.method} ${apiPath(endpoint)}"

    private fun percentEncode(text: String, allowed: String): String {
      val out = StringBuilder()
      for (byte in text.toByteArray(Charsets.UTF_8)) {
        val c = (byte.toInt() and 0xFF).toChar()
        if (byte >= 0 && c in allowed) out.append(c)
        else
          out
            .append('%')
            .append("0123456789ABCDEF"[(byte.toInt() shr 4) and 0xF])
            .append("0123456789ABCDEF"[byte.toInt() and 0xF])
      }
      return out.toString()
    }
  }
}
