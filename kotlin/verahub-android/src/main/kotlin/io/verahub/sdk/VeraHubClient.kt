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
 * val client = VeraHubClient(context, VeraHubEnvironment.sandbox, user.id, consent) { userId ->
 *   myBackend.verahubToken(userId)
 * }
 * val offers = client.offers()
 * val firstPage = offers.loadNext()
 * ```
 */
public class VeraHubClient
private constructor(
  environment: VeraHubEnvironment,
  /** The end user this client acts for. */
  public val userId: String,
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
  private val session = Session(environment, userId, token, transport, clock, context, log, scope)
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
   * @param consent The consent the user has given. Pass changes to [updateConsent].
   * @param logLevel How much the SDK writes to Logcat; off by default.
   * @param token Returns a user token for `userId` from your backend. The client calls it when it
   *   starts, because it then sends the consent; when VeraHub says the token expired; and again,
   *   after growing pauses for its own background sends, after VeraHub refused a token or the
   *   callback threw. It runs on a background dispatcher of the client, not in the caller's
   *   context. An exception it throws is rethrown unchanged by the call that needed the token; a
   *   cancellation it throws itself, such as by its own `withTimeout`, fails the call with
   *   [VeraHubException.Kind.UNEXPECTED] instead, so the call does not end as cancelled.
   */
  public constructor(
    context: Context,
    environment: VeraHubEnvironment,
    userId: String,
    consent: Consent,
    logLevel: VeraHubLogLevel = VeraHubLogLevel.OFF,
    token: suspend (userId: String) -> String,
  ) : this(
    environment,
    userId,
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
    consent: Consent,
    token: suspend (userId: String) -> String,
    transport: Transport,
    clock: SdkClock? = null,
    dispatcher: CoroutineDispatcher? = null,
    logLevel: VeraHubLogLevel = VeraHubLogLevel.OFF,
  ) : this(
    VeraHubEnvironment.custom("https://publisher-api.invalid"),
    userId,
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
      val query = (Endpoint.benefitKinds + Endpoint.limit(pageSize)).toMutableList()
      if (category != null) query += "category" to category
      if (cursor != null) query += "cursor" to cursor
      val endpoint = Endpoint.get("offers", query = query)
      val json = session.json(endpoint)
      session.read(endpoint, json) { page ->
        val feedId = page.string("feedId")
        // One feed load keeps the feedId of its first page, and the time it was loaded.
        val load = feed ?: FeedLoad(feedId, session.clock.now()).also { feed = it }
        PagedList.Page(
          page.array("items").readable("the offers", log) { Wire.offer(it, load) },
          page.stringOrNull("nextCursor"),
        )
      }
    }
  }

  /** Every category, in VeraHub's order, each with the number of offers listed in it. */
  public suspend fun categories(): List<CategorySummary> {
    val endpoint = Endpoint.get("categories", query = Endpoint.benefitKinds)
    val json = session.json(endpoint)
    return session.read(endpoint, json) {
      it.array("items").readable("the categories", log, Wire::category)
    }
  }

  /** The detail of an offer from a list, with what belongs to the user. */
  public suspend fun offerDetail(offer: Offer): OfferDetail = loadOfferDetail(offer.id, offer.feed)

  /**
   * The detail of an offer by its id, for an offer opened from elsewhere, such as a deep link or a
   * holding.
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
    val query = Endpoint.benefitKinds.toMutableList()
    // The feed load it was opened from, so the open traces back to its list; VeraHub ignores one
    // that is too old.
    if (feed != null) query += "feedId" to feed.id
    val endpoint = Endpoint.get("offers", Session.pathId(offerId), query = query)
    val json = session.json(endpoint)
    return session.read(endpoint, json) { Wire.offerDetail(it, feed) }
  }

  // Coupons

  /** Reveals a coupon to the user: gives them a code, or tells why they cannot get one now. */
  public suspend fun reveal(benefit: Benefit): RevealResult = reveal(benefit.id)

  /**
   * Reveals a coupon by its benefit's id, such as a holding's [Holding.benefitId] after a cooldown.
   */
  public suspend fun reveal(benefitId: String): RevealResult {
    val endpoint = Endpoint.post("benefits", Session.pathId(benefitId), "reveal")
    val answer = session.jsonOrProblem(endpoint)
    val json = answer.getOrElse { error ->
      val problem = error as Problem
      val reason = Wire.unavailableReason(problem) ?: throw session.error(problem)
      return RevealResult.Unavailable(reason)
    }
    return session.read(endpoint, json, Wire::revealResult)
  }

  /**
   * What the user holds, newest first.
   *
   * @param pageSize Up to this many entries per page, 1 to 100: a smaller size counts as 1, a
   *   larger one as 100. `null` for VeraHub's default of 50.
   */
  public fun holdings(pageSize: Int? = null): PagedList<HoldingEntry> = PagedList { cursor ->
    val query = (Endpoint.benefitKinds + Endpoint.limit(pageSize)).toMutableList()
    if (cursor != null) query += "cursor" to cursor
    val endpoint = Endpoint.get("holdings", query = query)
    val json = session.json(endpoint)
    session.read(endpoint, json) { page ->
      PagedList.Page(
        page.array("items").readable("the holdings", log, Wire::holdingEntry),
        page.stringOrNull("nextCursor"),
      )
    }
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
    public const val SDK_VERSION: String = "0.1.0"
  }
}
