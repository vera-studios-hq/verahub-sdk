package io.verahub.sdk.internal

import io.verahub.sdk.Consent
import io.verahub.sdk.FeedLoad
import io.verahub.sdk.VeraHubException
import java.lang.ref.WeakReference
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Sends the consent and the queued events. Consent is sent when the client starts and on each
 * change; events leave the device only with analytics consent, and only after the consent was sent.
 * The queue is in memory: it is sent every few seconds, when it is full, and when the app goes to
 * the background, and a batch that failed a few times is dropped.
 *
 * A send VeraHub or the connection cannot take now, or that the token callback or VeraHub's refusal
 * of the token stopped, pauses every send for a growing time. A send VeraHub refuses for good, such
 * as an invalid request, stops the client's own sends, and drops the queue, until the consent
 * changes.
 *
 * Its state is guarded by one lock, never held while a request is under way.
 */
internal class EventPipeline(
  private val session: Session,
  consent: Consent,
  private val scope: CoroutineScope,
) {
  private class Queued(
    val event: ClientEvent,
    val feed: FeedLoad,
    /** The consent's withdrawal count when the view was queued; a later withdrawal drops it. */
    val withdrawals: Int,
    var failures: Int = 0,
  )

  /** What a failed send means for the next ones. */
  private sealed class Outcome {
    /** Not a failure: the send no longer applied, or the client ended. */
    object Ignore : Outcome()

    /** A pause, at least [retryAfter] seconds. */
    class Pause(val retryAfter: Long?) : Outcome()

    object Stop : Outcome()
  }

  private val lock = Any()

  /** The newest consent, its number, and how often analytics consent was withdrawn. */
  private var consent = consent
  private var version = 0
  private var withdrawals = 0
  private var sentVersion: Int? = null
  private var queue = ArrayList<Queued>()

  /** The send under way; every flush waits for it. */
  private var sending: Job? = null
  private var flushAgain = false
  private var ended = false
  private var loop: Job? = null
  private var failedSends = 0
  private var pausedUntil: Instant? = null
  private var stopped = false

  /** The consent number the pause or stop belongs to; a newer consent lifts both. */
  private var pausedVersion = 0

  /**
   * Sends the consent now and then the queue every few seconds, until the client ends. The loop
   * holds the pipeline weakly, so it ends once a client the app dropped is collected.
   */
  fun start() {
    synchronized(lock) {
      if (loop != null || ended) return
      val pipeline = WeakReference(this)
      val clock = session.clock
      loop = scope.launch {
        pipeline.get()?.flush()
        while (true) {
          clock.sleep(INTERVAL)
          (pipeline.get() ?: return@launch).flush()
        }
      }
    }
  }

  /** Records a change of consent at once and sends it soon; an unchanged consent is not sent. */
  fun setConsent(consent: Consent) {
    val changed =
      synchronized(lock) {
        if (this.consent == consent) return@synchronized false
        // Views queued before a withdrawal never leave, also when consent is given again.
        if (this.consent.analytics && !consent.analytics) withdrawals += 1
        this.consent = consent
        version += 1
        true
      }
    if (changed) scope.launch { flush() }
  }

  fun enqueue(event: ClientEvent, feed: FeedLoad) {
    val full =
      synchronized(lock) {
        if (!consent.analytics || ended || stopped) return
        queue.add(Queued(event, feed, withdrawals))
        if (queue.size > CAPACITY) {
          session.log.error { "The event queue is full; dropping the oldest offer view." }
          queue.subList(0, queue.size - CAPACITY).clear()
        }
        queue.size >= BATCH_SIZE
      }
    if (full) scope.launch { flush() }
  }

  fun end() {
    val loop =
      synchronized(lock) {
        ended = true
        queue.clear()
        this.loop.also { this.loop = null }
      }
    loop?.cancel()
  }

  /** Whether a send now would carry offer views. */
  fun hasViewsToSend(): Boolean =
    synchronized(lock) { !ended && !stopped && consent.analytics && queue.isNotEmpty() }

  /**
   * Sends the consent if it has not been sent, then the queue in batches; does nothing while sends
   * are paused or stopped. A send under way is not started twice: the call waits for it, and it
   * sends once more for what was queued meanwhile. Cancelling a call cancels the send under way for
   * every call waiting on it; what it did not send stays queued, and the periodic send takes it and
   * any newer consent up.
   */
  suspend fun flush() {
    if (!currentCoroutineContext().isActive) return
    val send =
      synchronized(lock) {
        if (ended) return
        sending?.also { flushAgain = true } ?: startSending()
      }
    send.start()
    try {
      send.join()
    } catch (e: CancellationException) {
      send.cancel()
      throw e
    }
  }

  /**
   * A send, called with the lock held. The send clears [sending] itself, in the same step as its
   * decision not to send again; clearing it on completion only covers a send cancelled before it
   * ran, which would otherwise keep every later flush waiting on it.
   */
  private fun startSending(): Job {
    val job = scope.launch(start = CoroutineStart.LAZY) { sendUntilDone() }
    sending = job
    job.invokeOnCompletion { synchronized(lock) { if (sending === job) sending = null } }
    return job
  }

  private suspend fun sendUntilDone() {
    val self = currentCoroutineContext()[Job]
    try {
      while (true) {
        val proceed =
          synchronized(lock) {
            flushAgain = false
            mayFlush().also { if (!it) sending = null }
          }
        if (!proceed) return
        flushOnce()
        val active = currentCoroutineContext().isActive
        val again =
          synchronized(lock) { (flushAgain && !ended && active).also { if (!it) sending = null } }
        if (!again) return
      }
    } finally {
      synchronized(lock) { if (sending === self) sending = null }
    }
  }

  /** Called with the lock held. */
  private fun mayFlush(): Boolean {
    if (version != pausedVersion) {
      pausedVersion = version
      failedSends = 0
      pausedUntil = null
      stopped = false
    }
    if (stopped) return false
    val until = pausedUntil
    return until == null || !session.clock.now().isBefore(until)
  }

  private suspend fun flushOnce() {
    val (current, version) =
      synchronized(lock) {
        if (!consent.analytics) queue.clear()
        consent to version
      }
    if (synchronized(lock) { sentVersion } != version) {
      try {
        val body = Wire.consent(current.analytics, current.personalisation)
        // A newer consent replaces this one, and is sent next.
        session.dataOrProblem(
          Endpoint.send("PUT", "consent") { body }
            .onlyIf { synchronized(lock) { this.version } == version },
        )
        synchronized(lock) {
          sentVersion = version
          succeeded()
        }
      } catch (e: Throwable) {
        when (val outcome = outcome(e)) {
          Outcome.Ignore -> {}
          is Outcome.Pause -> {
            session.log.error { "Sending the consent failed; it is sent again later: $e" }
            synchronized(lock) { pause(outcome.retryAfter) }
          }
          Outcome.Stop -> {
            session.log.error {
              "VeraHub refused the consent; it is sent again when it changes: $e"
            }
            synchronized(lock) { stop() }
          }
        }
        return
      }
    }

    while (true) {
      // Views from before a withdrawal, or of a feed load the API no longer takes, never leave.
      val (batch, withdrawals) =
        synchronized(lock) {
          if (sentVersion != this.version || !consent.analytics || ended) return
          val now = session.clock.now()
          queue.removeAll { it.withdrawals != withdrawals || it.feed.isExpired(now) }
          if (queue.isEmpty()) return
          queue.take(REQUEST_LIMIT).map { it.event } to withdrawals
        }
      val ids = batch.map { it.id }.toSet()
      try {
        // `sentAt` is stamped at each attempt, so the server can correct the device's clock.
        val clock = session.clock
        session.dataOrProblem(
          Endpoint.send("POST", "events") { Wire.sendEvents(clock.now(), batch) }
            .onlyIf { synchronized(lock) { consent.analytics && this.withdrawals == withdrawals } },
        )
        synchronized(lock) {
          queue.removeAll { it.event.id in ids }
          succeeded()
        }
      } catch (e: Throwable) {
        when (val outcome = outcome(e)) {
          Outcome.Ignore ->
            synchronized(lock) {
              if (!consent.analytics) queue.clear()
              val now = this.withdrawals
              queue.removeAll { it.withdrawals != now }
            }
          is Outcome.Pause -> {
            val dropped =
              synchronized(lock) {
                val before = queue.size
                for (queued in queue) if (queued.event.id in ids) queued.failures += 1
                queue.removeAll { it.failures >= ATTEMPTS }
                pause(outcome.retryAfter)
                before - queue.size
              }
            session.log.error {
              "Sending ${batch.size} offer views failed${if (dropped > 0) "; dropped $dropped" else ""}: $e"
            }
          }
          Outcome.Stop -> {
            session.log.error { "VeraHub refused ${batch.size} offer views; no more are sent: $e" }
            synchronized(lock) { stop() }
          }
        }
        return
      }
    }
  }

  /** Called with the lock held. */
  private fun succeeded() {
    failedSends = 0
    pausedUntil = null
  }

  /** Called with the lock held. */
  private fun pause(retryAfter: Long?) {
    failedSends += 1
    val growing = minOf(FIRST_PAUSE * 2.0.pow(failedSends - 1), LONGEST_PAUSE)
    val seconds = maxOf(growing, retryAfter?.toDouble() ?: 0.0)
    pausedUntil = session.clock.now().plusMillis((seconds * 1000).toLong())
  }

  /** Called with the lock held. */
  private fun stop() {
    stopped = true
    queue.clear()
  }

  private fun outcome(error: Throwable): Outcome =
    when (error) {
      is CancellationException,
      is Abandoned -> Outcome.Ignore
      is Problem ->
        if (error.status == 429 || error.status >= 500 || error.code in refusedTokenCodes) {
          Outcome.Pause(error.retryAfter)
        } else {
          Outcome.Stop
        }
      is VeraHubException ->
        when {
          error.kind == VeraHubException.Kind.SIGNED_OUT -> Outcome.Ignore
          error.badToken ||
            error.kind == VeraHubException.Kind.NO_CONNECTION ||
            (error.kind == VeraHubException.Kind.UNEXPECTED && error.status == null) ->
            Outcome.Pause(null)
          else -> Outcome.Stop
        }
      // The token callback's own error.
      else -> Outcome.Pause(null)
    }

  companion object {
    /** Seconds between sends. */
    const val INTERVAL = 5.0

    /** Queued events that trigger a send at once. */
    const val BATCH_SIZE = 20

    /** The API takes at most this many events per request. */
    const val REQUEST_LIMIT = 100

    /** The most events held; the oldest go first. */
    const val CAPACITY = 500

    /** Failed sends after which an event is dropped. */
    const val ATTEMPTS = 3

    /** The pause after a first failed send, in seconds; each next one doubles it. */
    const val FIRST_PAUSE = 5.0

    /** The longest pause, in seconds. */
    const val LONGEST_PAUSE = 300.0

    private val refusedTokenCodes =
      setOf("user-mismatch", "user-token-invalid", "user-token-expired")
  }
}
