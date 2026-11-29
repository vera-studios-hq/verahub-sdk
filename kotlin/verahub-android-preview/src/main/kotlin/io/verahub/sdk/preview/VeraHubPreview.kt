package io.verahub.sdk.preview

import io.verahub.sdk.Consent
import io.verahub.sdk.InternalVeraHubApi
import io.verahub.sdk.RevealUnavailableReason
import io.verahub.sdk.VeraHubClient
import io.verahub.sdk.internal.SdkClock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher

/**
 * A [VeraHubClient] that answers from sample data, with no network and no backend: to build and
 * preview screens before your backend issues tokens.
 *
 * The sample data are the publisher spec's examples, the fixtures every VeraHub SDK is tested
 * against. Codes start with `PREVIEW-` and work in no shop. Use it in debug builds, Compose
 * previews, and tests only (`debugImplementation`); a release build should not contain it.
 *
 * ```kotlin
 * @Preview
 * @Composable
 * fun OfferListPreview() {
 *   val preview = remember { VeraHubPreview() }
 *   OfferList(client = preview.client)
 * }
 * ```
 */
public class VeraHubPreview
@InternalVeraHubApi
public constructor(
  userId: String,
  consent: Consent,
  reveal: RevealBehaviour,
  latency: Duration,
  clock: SdkClock?,
  dispatcher: CoroutineDispatcher?,
) {
  /** What a reveal answers in the preview. */
  public sealed class RevealBehaviour {
    /**
     * A benefit the user does not hold gives them a new code. One they hold answers as a deployment
     * does: [io.verahub.sdk.RevealResult.Cooldown] with the held code while a new one is still to
     * come, as for the sample's held benefit, and [io.verahub.sdk.RevealResult.AlreadyHeld]
     * otherwise.
     */
    public object Succeed : RevealBehaviour()

    /** Every reveal answers as if the benefit were unavailable for this [reason]. */
    public class Unavailable(public val reason: RevealUnavailableReason) : RevealBehaviour()

    /**
     * Every reveal is refused as one over the user's reveal limit: it throws a
     * [io.verahub.sdk.VeraHubException] of the kind
     * [io.verahub.sdk.VeraHubException.Kind.RATE_LIMITED] whose `retryAfter` is this long, rounded
     * up to whole seconds as VeraHub sends it and kept between 1 second and a day.
     *
     * A deployment's reveal wait can be up to 60 seconds. Choose more than 10 seconds to see the
     * state your users reach: the call throws at once. The client waits out 10 seconds or less
     * itself and tries again, so with such a wait the call takes about twice it and then throws,
     * where a deployment usually answers after the wait.
     */
    public class RateLimited(public val retryAfter: Duration) : RevealBehaviour()
  }

  /** An offer view the client sent, as VeraHub would have received it. */
  public data class SentView(
    public val offerId: String,
    public val feedId: String,
    public val occurredAt: Instant,
  )

  private val server = PreviewServer(reveal, latency, clock?.now() ?: Instant.now())

  /** The client to pass to your screens. */
  public val client: VeraHubClient =
    VeraHubClient(
      userId = userId,
      consent = consent,
      token = { "preview-token" },
      transport = server,
      clock = clock,
      dispatcher = dispatcher,
    )

  /**
   * Creates a preview client.
   *
   * @param userId The end user the client acts for.
   * @param consent The consent the user has given.
   * @param reveal What a reveal answers.
   * @param latency How long each answer takes, to show your loading states.
   */
  @OptIn(InternalVeraHubApi::class)
  public constructor(
    userId: String = "preview-user",
    consent: Consent = Consent(analytics = true, personalisation = true),
    reveal: RevealBehaviour = RevealBehaviour.Succeed,
    latency: Duration = 300.milliseconds,
  ) : this(userId, consent, reveal, latency, null, null)

  /**
   * The offer views the client has sent so far: offers your app reported visible for a second.
   *
   * A view appears only after the one-second timer and the client's next send, up to about six
   * seconds after the offer became visible.
   */
  public val sentViews: List<SentView>
    get() = server.sentViews
}
