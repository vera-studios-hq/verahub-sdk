package io.verahub.sdk.internal

import io.verahub.sdk.VeraHubLogLevel

/** Where log lines go: Logcat in an app, the test's output in tests. */
internal fun interface LogSink {
  fun write(level: VeraHubLogLevel, text: String)
}

/** The SDK's log, off by default. It never contains a token or a code. */
internal class Log(private val level: VeraHubLogLevel, private val sink: LogSink) {
  fun error(message: () -> String) = write(VeraHubLogLevel.ERROR, message)

  fun info(message: () -> String) = write(VeraHubLogLevel.INFO, message)

  fun debug(message: () -> String) = write(VeraHubLogLevel.DEBUG, message)

  private inline fun write(messageLevel: VeraHubLogLevel, message: () -> String) {
    if (level == VeraHubLogLevel.OFF || messageLevel.ordinal > level.ordinal) return
    sink.write(messageLevel, message())
  }
}
