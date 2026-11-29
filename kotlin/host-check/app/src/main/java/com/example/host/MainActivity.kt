package com.example.host

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import io.verahub.sdk.Consent
import io.verahub.sdk.RevealResult
import io.verahub.sdk.VeraHubClient
import io.verahub.sdk.VeraHubEnvironment
import io.verahub.sdk.VeraHubException
import io.verahub.sdk.preview.VeraHubPreview
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Uses each kind of public API an app uses: the constructors, suspend calls, results, errors. */
class MainActivity : Activity() {
  private val scope = MainScope()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val text = TextView(this)
    setContentView(text)
    val live =
      VeraHubClient(this, VeraHubEnvironment.sandbox, "u-1", Consent(analytics = true, personalisation = false)) {
        "token from the app's backend"
      }
    live.signOut()
    val client = VeraHubPreview().client
    scope.launch {
      try {
        val offers = client.offers(pageSize = 10).loadNext()
        client.offerBecameVisible(offers.first())
        text.text =
          when (val result = client.reveal(offers.first().benefits.first())) {
            is RevealResult.Revealed -> result.holding.coupon?.code
            is RevealResult.AlreadyHeld -> result.holding.coupon?.code
            is RevealResult.Cooldown -> "A new code from ${result.nextRevealAt}"
            is RevealResult.Unavailable -> result.reason.toString()
          }
      } catch (e: VeraHubException) {
        text.text =
          when (e.kind) {
            VeraHubException.Kind.NO_CONNECTION -> "offline"
            else -> e.message
          }
      }
    }
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }
}
