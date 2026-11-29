package io.verahub.sdk.internal

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import io.verahub.sdk.VeraHubLogLevel
import java.lang.ref.WeakReference

/** The values of this device and app, from the system. */
internal fun androidClientContext(context: Context): ClientContext {
  val app =
    try {
      @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
    } catch (e: PackageManager.NameNotFoundException) {
      null
    }
  val build = app?.let {
    if (Build.VERSION.SDK_INT >= 28) it.longVersionCode.toString()
    else @Suppress("DEPRECATION") it.versionCode.toString()
  }
  val device = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifEmpty { null }
  return ClientContext(
    os = "android/${Build.VERSION.RELEASE}",
    app = app?.versionName,
    build = build,
    device = device,
  )
}

/** Logcat, under the tag `VeraHub`. */
internal object LogcatSink : LogSink {
  override fun write(level: VeraHubLogLevel, text: String) {
    when (level) {
      VeraHubLogLevel.ERROR -> android.util.Log.e("VeraHub", text)
      VeraHubLogLevel.INFO -> android.util.Log.i("VeraHub", text)
      else -> android.util.Log.d("VeraHub", text)
    }
  }
}

/**
 * Calls [onBackground] when the app's UI is no longer visible, which the system reports to every
 * component callback. It holds the client weakly, so a client the app dropped without signing out
 * can still be collected; the callback then unregisters itself the next time it is called.
 */
internal class BackgroundObserver(context: Context, private val onBackground: () -> Unit) {
  private val application = context.applicationContext ?: context
  // The system holds the callbacks, and they hold the handler weakly; this observer, which the
  // client holds, keeps the handler alive as long as the client.
  private val callbacks = Callbacks(application, WeakReference(onBackground))

  init {
    application.registerComponentCallbacks(callbacks)
  }

  fun stop() {
    application.unregisterComponentCallbacks(callbacks)
  }

  private class Callbacks(
    private val application: Context,
    private val onBackground: WeakReference<() -> Unit>,
  ) : ComponentCallbacks2 {
    override fun onTrimMemory(level: Int) {
      @Suppress("DEPRECATION") if (level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
      val handler = onBackground.get()
      if (handler == null) {
        application.unregisterComponentCallbacks(this)
      } else {
        handler()
      }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    @Deprecated("Deprecated in Java") override fun onLowMemory() {}
  }
}
