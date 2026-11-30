package io.verahub.sdk.internal

import io.verahub.sdk.FeedLoad
import io.verahub.sdk.Offer
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Turns the app's visibility reports into offer views: an offer visible for one second is one view,
 * once per feed load and offer, and only with analytics consent.
 */
internal class ViewTracker(
  analytics: Boolean,
  private val clock: SdkClock,
  private val log: Log,
  private val scope: CoroutineScope,
  private val viewed: (ClientEvent, FeedLoad) -> Unit,
) {
  private data class Key(val feedId: String, val offerId: String)

  private class Visible(val id: Any, val feed: FeedLoad, var timer: Job? = null)

  private val lock = Any()
  private var analytics = analytics
  private var ended = false
  private val visible = HashMap<Key, Visible>()
  private val counted = HashSet<Key>()

  fun becameVisible(offer: Offer) {
    val feed = offer.feed
    if (feed?.loadedAt == null) {
      log.debug {
        "Offer ${offer.id} was not listed by this client; its visibility is not counted."
      }
      return
    }
    if (feed.isExpired(clock.now())) {
      log.debug { "Offer ${offer.id} is from a feed load over a day old; load the list again." }
      return
    }
    val key = Key(feed.id, offer.id)
    synchronized(lock) {
      if (!analytics || ended || key in counted || key in visible) return
      val entry = Visible(Any(), feed)
      visible[key] = entry
      entry.timer = scope.launch {
        clock.sleep(VIEW_DURATION)
        elapsed(key, entry.id)
      }
    }
  }

  fun becameHidden(offer: Offer) {
    val feedId = offer.feedId ?: return
    synchronized(lock) { visible.remove(Key(feedId, offer.id)) }?.timer?.cancel()
  }

  /** Without analytics consent, running timers stop and new reports are ignored. */
  fun setAnalytics(analytics: Boolean) {
    val stopped =
      synchronized(lock) {
        this.analytics = analytics
        if (analytics) emptyList() else stopAll()
      }
    stopped.forEach { it.cancel() }
  }

  fun end() {
    val stopped =
      synchronized(lock) {
        ended = true
        stopAll()
      }
    stopped.forEach { it.cancel() }
  }

  private fun stopAll(): List<Job> {
    val timers = visible.values.mapNotNull { it.timer }
    visible.clear()
    return timers
  }

  private fun elapsed(key: Key, id: Any) {
    val feed =
      synchronized(lock) {
        val entry = visible[key]
        if (entry == null || entry.id !== id || !analytics || ended) return
        visible.remove(key)
        if (counted.add(key)) entry.feed else null
      } ?: return
    log.debug { "Offer ${key.offerId} was viewed in feed ${key.feedId}." }
    viewed(
      ClientEvent(
        id = UUID.randomUUID().toString(),
        name = "offerViewed",
        occurredAt = clock.now(),
        properties = mapOf("offerId" to key.offerId, "feedId" to key.feedId),
      ),
      feed,
    )
  }

  companion object {
    /** How long, in seconds, an offer must stay visible to count as viewed. */
    const val VIEW_DURATION = 1.0
  }
}
