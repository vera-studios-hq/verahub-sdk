package io.verahub.sdk.preview

import io.verahub.sdk.BenefitKind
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
 * A stand-in for VeraHub whose [client] answers from sample data, with no network and no backend:
 * to build and preview screens before your backend issues tokens. It records what the client sends
 * it ([sentViews]).
 *
 * The sample data are the publisher spec's examples, the fixtures every VeraHub SDK is tested
 * against. Codes start with `PREVIEW-` and work in no shop. Use it in debug builds, Compose
 * previews, and tests only (`debugImplementation`); a release build should not contain it.
 *
 * ```kotlin
 * @Preview
 * @Composable
 * fun OfferListPreview() {
 *   val preview = remember { VeraHubPreviewServer(setOf(BenefitKind.COUPON)) }
 *   OfferList(client = preview.client)
 * }
 * ```
 */
public class VeraHubPreviewServer
@InternalVeraHubApi
public constructor(
  benefitKinds: Set<BenefitKind>,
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
     * A coupon the user holds no code of gives them a new one:
     * [io.verahub.sdk.RevealResult.Revealed] with `created` true. One they hold a code of answers
     * as a deployment does: that code, with `created` false, as for the sample's coupon whose
     * waiting period runs.
     */
    public object Succeed : RevealBehaviour()

    /**
     * Every reveal of a coupon the user holds no code of answers as if the coupon were unavailable
     * for this [reason]; one they hold a code of answers that code, as on a deployment.
     * [RevealUnavailableReason.Other] answers a refusal this SDK version does not know.
     */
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

  private val transport = PreviewTransport(reveal, latency, clock?.now() ?: Instant.now())

  /** The client to pass to your screens. */
  public val client: VeraHubClient =
    VeraHubClient(
      userId = userId,
      benefitKinds = benefitKinds,
      consent = consent,
      token = { "preview-token" },
      transport = transport,
      clock = clock,
      dispatcher = dispatcher,
    )

  /**
   * Creates a preview client.
   *
   * @param benefitKinds The benefit kinds your screens show, as for [VeraHubClient].
   * @param userId The end user the client acts for.
   * @param consent The consent the user has given.
   * @param reveal What a reveal answers.
   * @param latency How long each answer takes, to show your loading states.
   */
  @OptIn(InternalVeraHubApi::class)
  public constructor(
    benefitKinds: Set<BenefitKind>,
    userId: String = "preview-user",
    consent: Consent = Consent(analytics = true, personalisation = true),
    reveal: RevealBehaviour = RevealBehaviour.Succeed,
    latency: Duration = 300.milliseconds,
  ) : this(benefitKinds, userId, consent, reveal, latency, null, null)

  /**
   * The offer views the client has sent so far: offers your app reported visible for a second.
   *
   * A view appears only after the one-second timer and the client's next send, up to about six
   * seconds after the offer became visible.
   */
  public val sentViews: List<SentView>
    get() = transport.sentViews
}
