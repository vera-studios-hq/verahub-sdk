package io.verahub.sdk

import android.content.Context
import io.verahub.sdk.internal.BackgroundObserver
import io.verahub.sdk.internal.ClientContext
import io.verahub.sdk.internal.Endpoint
import io.verahub.sdk.internal.EventPipeline
import io.verahub.sdk.internal.Log
import io.verahub.sdk.internal.LogSink
import io.verahub.sdk.internal.LogcatSink
import io.verahub.sdk.internal.Problem
import io.verahub.sdk.internal.SdkClock
import io.verahub.sdk.internal.Session
import io.verahub.sdk.internal.SystemClock
import io.verahub.sdk.internal.Transport
import io.verahub.sdk.internal.UrlConnectionTransport
import io.verahub.sdk.internal.ViewTracker
import io.verahub.sdk.internal.Wire
import io.verahub.sdk.internal.androidClientContext
import io.verahub.sdk.internal.array
import io.verahub.sdk.internal.readable
import io.verahub.sdk.internal.string
import io.verahub.sdk.internal.stringOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The VeraHub client for one end user of your app.
 *
 * Create one when a user signs in and keep it while they stay signed in; when they sign out or
 * another user signs in, call [signOut] and create a new client. The client keeps nothing on disk:
 * its token, offer views, and timers live in memory and end with it.
 *
 * ```kotlin
 * val client =
 *   VeraHubClient(context, VeraHubEnvironment.sandbox, user.id, setOf(BenefitKind.COUPON), consent) {
 *     userId ->
 *     myBackend.verahubToken(userId)
 *   }
 * val offers = client.offers()
 * val firstPage = offers.loadNext()
 * ```
 */
public class VeraHubClient
private constructor(
  environment: VeraHubEnvironment,
  /** The end user this client acts for. */
  public val userId: String,
  benefitKinds: Set<BenefitKind>,
  consent: Consent,
  logLevel: VeraHubLogLevel,
  token: suspend (userId: String) -> String,
  transport: Transport,
  clock: SdkClock,
  context: ClientContext,
  logSink: LogSink,
  dispatcher: CoroutineDispatcher,
  background: Context?,
) {
  private val log = Log(logLevel, logSink)
  // Nothing the scope's coroutines hold refers to the client, so a client the app drops without
  // signing out can be collected, and its periodic send then ends.
  private val scope = log.let { log ->
    CoroutineScope(
      SupervisorJob() +
        dispatcher +
        CoroutineExceptionHandler { _, error -> log.error { "A background task failed: $error" } },
    )
  }
  private val session =
    Session(environment, userId, benefitKinds, token, transport, clock, context, log, scope)
  private val pipeline = EventPipeline(session, consent, scope)
  private val views =
    ViewTracker(consent.analytics, clock, log, scope) { event, feed ->
      pipeline.enqueue(event, feed)
    }
  private val backgroundObserver = background?.let { BackgroundObserver(it) { wentToBackground() } }

  init {
    pipeline.start()
  }

  /**
   * Creates a client for one end user.
   *
   * @param context Any context of your app; the client keeps its application context, to send
   *   queued offer views when the app goes to the background and to name the app's version.
   * @param environment The deployment your backend's user tokens come from.
   * @param userId Your id of the user, as your backend names them when it asks VeraHub for a token:
   *   1 to 128 letters, digits, `.`, `_`, `~`, or `-`, starting with a letter or digit.
   * @param benefitKinds The benefit kinds your screens show, such as `setOf(BenefitKind.COUPON)`.
   *   VeraHub sends offers and counts for these kinds only, so a kind a later SDK version knows
   *   never reaches a build that does not state it. Without a kind, every call fails with
   *   [VeraHubException.Kind.MISCONFIGURED].
   * @param consent The consent the user has given. Pass changes to [updateConsent].
   * @param logLevel How much the SDK writes to Logcat; off by default.
   * @param token Returns a user token for `userId` from your backend. The client calls it when it
   *   starts, because it then sends the consent; when VeraHub says the token expired; and again,
   *   after growing pauses for its own background sends, after VeraHub refused a token or the
   *   callback threw. It runs on a background dispatcher of the client, not in the caller's
   *   context. An exception it throws is rethrown unchanged by the call that needed the token; a
   *   cancellation it throws itself, such as by its own `withTimeout`, fails the call with
   *   [VeraHubException.Kind.UNEXPECTED] instead, so the call does not end as cancelled. A value
   *   that cannot be a token (empty, or with a character a header cannot carry, such as a trailing
   *   newline) is never sent: the call fails with [VeraHubException.Kind.MISCONFIGURED], without
   *   the value in the exception or the log, and the next call asks the callback again.
   */
  public constructor(
    context: Context,
    environment: VeraHubEnvironment,
    userId: String,
    benefitKinds: Set<BenefitKind>,
    consent: Consent,
    logLevel: VeraHubLogLevel = VeraHubLogLevel.OFF,
    token: suspend (userId: String) -> String,
  ) : this(
    environment,
    userId,
    benefitKinds,
    consent,
    logLevel,
    token,
    UrlConnectionTransport,
    SystemClock,
    androidClientContext(context),
    LogcatSink,
    Dispatchers.Default,
    context,
  )

  /** A client on another transport, clock, and dispatcher, for the preview module and tests. */
  @InternalVeraHubApi
  public constructor(
    userId: String,
    benefitKinds: Set<BenefitKind>,
    consent: Consent,
    token: suspend (userId: String) -> String,
    transport: Transport,
    clock: SdkClock? = null,
    dispatcher: CoroutineDispatcher? = null,
    logLevel: VeraHubLogLevel = VeraHubLogLevel.OFF,
  ) : this(
    VeraHubEnvironment.custom("https://publisher-api.invalid"),
    userId,
    benefitKinds,
    consent,
    logLevel,
    token,
    transport,
    clock ?: SystemClock,
    ClientContext(os = "android", app = null, build = null, device = null),
    { _, text -> println("[VeraHub] $text") },
    dispatcher ?: Dispatchers.Default,
    null,
  )

  /** A client for the tests, with every dependency given. */
  internal constructor(
    environment: VeraHubEnvironment,
    userId: String,
    benefitKinds: Set<BenefitKind>,
    consent: Consent,
    token: suspend (userId: String) -> String,
    transport: Transport,
    clock: SdkClock,
    context: ClientContext,
    logSink: LogSink,
    dispatcher: CoroutineDispatcher,
    logLevel: VeraHubLogLevel = VeraHubLogLevel.DEBUG,
  ) : this(
    environment,
    userId,
    benefitKinds,
    consent,
    logLevel,
    token,
    transport,
    clock,
    context,
    logSink,
    dispatcher,
    null,
  )

  // Offers

  /**
   * The offers listed for the user, newest feed load: each call starts a new one.
   *
   * @param category Only offers in this category, by its key; `null` for all.
   * @param pageSize Up to this many offers per page, 1 to 100: a smaller size counts as 1, a larger
   *   one as 100. `null` for VeraHub's default of 50.
   */
  public fun offers(category: String? = null, pageSize: Int? = null): PagedList<Offer> {
    var feed: FeedLoad? = null
    return PagedList { cursor ->
      val query = Endpoint.limit(pageSize).toMutableList()
      if (category != null) query += "category" to category
      if (cursor != null) query += "cursor" to cursor
      val endpoint = Endpoint.get("offers", query = query)
      val json = session.json(endpoint)
      session.read(endpoint, json) { page ->
        val feedId = page.string("feedId")
        // One feed load keeps the feedId of its first page, and the time it was loaded.
        val load = feed ?: FeedLoad(feedId, session.clock.now()).also { feed = it }
        PagedList.Page(
          page.array("items").readable("the offers", log) { Wire.offer(it, load, log) },
          page.stringOrNull("nextCursor"),
        )
      }
    }
  }

  /** Every category, in VeraHub's order, each with the number of offers listed in it. */
  public suspend fun categories(): List<CategorySummary> {
    val endpoint = Endpoint.get("categories")
    val json = session.json(endpoint)
    return session.read(endpoint, json) {
      it.array("items").readable("the categories", log, Wire::category)
    }
  }

  /** The detail of an offer from a list, with the user's coupon codes from it. */
  public suspend fun offerDetail(offer: Offer): OfferDetail = loadOfferDetail(offer.id, offer.feed)

  /**
   * The detail of an offer by its id, for an offer opened from elsewhere, such as a deep link or a
   * coupon code.
   */
  public suspend fun offerDetail(offerId: String): OfferDetail = loadOfferDetail(offerId, null)

  /**
   * The detail of an offer from a list by its id and the list's [Offer.feedId], for a detail screen
   * that gets only plain values, so the open is traced to that list. A `null` or empty [feedId] is
   * the same as [offerDetail] by id alone, and so is one longer than VeraHub takes (64 characters).
   * Views of the detail's offer are not counted; report them on the list's offers.
   */
  public suspend fun offerDetail(offerId: String, feedId: String?): OfferDetail {
    // A feedId VeraHub would refuse is left out, so a value the app stored never fails the call.
    val feed = feedId?.takeIf { it.codePointCount(0, it.length) in 1..64 }
    return loadOfferDetail(offerId, feed?.let { FeedLoad(it, null) })
  }

  private suspend fun loadOfferDetail(offerId: String, feed: FeedLoad?): OfferDetail {
    // The feed load it was opened from, so the open traces back to its list; VeraHub ignores one
    // that is too old.
    val query = if (feed != null) listOf("feedId" to feed.id) else emptyList()
    val id = Session.pathId(offerId, VeraHubException.Kind.OFFER_NOT_FOUND, "offer")
    val endpoint = Endpoint.get("offers", id, query = query)
    val json = session.json(endpoint)
    return session.read(endpoint, json) { Wire.offerDetail(it, feed, log) }
  }

  // Coupons

  /**
   * Reveals a coupon to the user: gives them a code, returns the one they hold, or tells why they
   * cannot get one now. The click-out of the code names the feed load of the coupon's offer.
   *
   * Reveal only when the user asks for a code. To show a code they have, read it: from the offer
   * detail's [OfferDetail.couponCodes], [couponCodes], or [couponCode]. A reveal after the waiting
   * period ([Coupon.nextRevealAt]) hands out a new code.
   */
  public suspend fun reveal(coupon: Coupon): RevealResult = reveal(coupon.id, coupon.feed?.id)

  /**
   * Reveals a coupon by its id, such as a coupon code's [CouponCodeCoupon.id] after its waiting
   * period, as [reveal] does for a coupon of an offer.
   */
  public suspend fun reveal(couponId: String): RevealResult = reveal(couponId, null)

  private suspend fun reveal(couponId: String, feedId: String?): RevealResult {
    val id = Session.bodyId(couponId, VeraHubException.Kind.COUPON_NOT_FOUND, "coupon")
    val endpoint = Endpoint.send("POST", "coupon-codes") { Wire.revealCoupon(id, feedId) }
    val answer = session.jsonOrProblem(endpoint)
    val json = answer.getOrElse { error ->
      val problem = error as Problem
      val reason = Wire.unavailableReason(problem) ?: throw session.error(problem)
      return RevealResult.Unavailable(reason)
    }
    val couponCode = session.read(endpoint, json.body, Wire::couponCode)
    return RevealResult.Revealed(couponCode, created = json.status == 201)
  }

  /**
   * The coupon codes the user holds, newest first, expired ones included.
   *
   * @param pageSize Up to this many codes per page, 1 to 100: a smaller size counts as 1, a larger
   *   one as 100. `null` for VeraHub's default of 50.
   */
  public fun couponCodes(pageSize: Int? = null): PagedList<CouponCode> = PagedList { cursor ->
    val query = Endpoint.limit(pageSize).toMutableList()
    if (cursor != null) query += "cursor" to cursor
    val endpoint = Endpoint.get("coupon-codes", query = query)
    val json = session.json(endpoint)
    session.read(endpoint, json) { page ->
      PagedList.Page(
        page.array("items").readable("the coupon codes", log, Wire::couponCode),
        page.stringOrNull("nextCursor"),
      )
    }
  }

  /** One coupon code the user holds, by its id, such as from a notification. */
  public suspend fun couponCode(couponCodeId: String): CouponCode {
    val id =
      Session.pathId(couponCodeId, VeraHubException.Kind.COUPON_CODE_NOT_FOUND, "coupon code")
    val endpoint = Endpoint.get("coupon-codes", id)
    val json = session.json(endpoint)
    return session.read(endpoint, json, Wire::couponCode)
  }

  // Consent and offer views

  /**
   * Passes a change of the user's consent. The client sends it to VeraHub and, without analytics
   * consent, stops counting offer views and drops those not yet sent.
   */
  public fun updateConsent(consent: Consent) {
    views.setAnalytics(consent.analytics)
    pipeline.setConsent(consent)
  }

  /**
   * Reports that an offer of a list became at least half visible.
   *
   * An offer that stays visible for one second counts as one view, once per feed load. Report
   * [offerBecameHidden] when less than half of it is visible again.
   */
  public fun offerBecameVisible(offer: Offer) {
    views.becameVisible(offer)
  }

  /** Reports that less than half of an offer is visible again. */
  public fun offerBecameHidden(offer: Offer) {
    views.becameHidden(offer)
  }

  // Ending

  /**
   * Ends the client when its user signs out or another user signs in: drops the token, the offer
   * views not yet sent, and the timers. Later calls throw [VeraHubException.Kind.SIGNED_OUT].
   */
  public fun signOut() {
    backgroundObserver?.stop()
    views.end()
    pipeline.end()
    session.end()
    scope.cancel()
  }

  /** Sends what is queued when the app went to the background. */
  internal fun wentToBackground() {
    if (session.isEnded) return
    scope.launch { pipeline.flush() }
  }

  public companion object {
    /** This SDK's version, as it names itself to VeraHub. */
    public const val SDK_VERSION: String = "0.2.0"
  }
}
