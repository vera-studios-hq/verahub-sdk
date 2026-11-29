package io.verahub.sdk.internal

import io.verahub.sdk.VeraHubClient
import java.util.Locale
import java.util.TimeZone

/**
 * The `VeraHub-Client` header: what a request comes from, as an RFC 9651 dictionary of strings.
 *
 * It carries exactly these seven values, the ones publishers have been told about; a new value is
 * announced to publishers before an SDK sends it.
 */
internal class ClientContext(
  /** `<platform>/<OS version>`. */
  private val os: String,
  private val app: String?,
  private val build: String?,
  private val device: String?,
  private val locale: () -> String? = {
    Locale.getDefault().toLanguageTag().takeUnless { it == "und" }
  },
  private val timeZone: () -> String? = { TimeZone.getDefault().id },
) {
  /** `<sdk name>/<version>`. */
  private val sdk = "android/${VeraHubClient.SDK_VERSION}"

  /** The header's value, in the spec's order of names; locale and time zone are read anew. */
  fun header(): String =
    listOf(
        "sdk" to sdk,
        "os" to os,
        "app" to app,
        "build" to build,
        "device" to device,
        "locale" to locale(),
        "tz" to timeZone(),
      )
      .filter { !it.second.isNullOrEmpty() }
      .joinToString(", ") { (name, value) -> "$name=${quoted(value!!)}" }

  companion object {
    /** An RFC 9651 string of at most 128 characters: printable ASCII, other characters replaced. */
    fun quoted(value: String): String {
      val text = StringBuilder("\"")
      var count = 0
      var index = 0
      while (index < value.length && count < 128) {
        val codePoint = value.codePointAt(index)
        index += Character.charCount(codePoint)
        count += 1
        val character = if (codePoint in 0x20..0x7E) codePoint.toChar() else '?'
        if (character == '\\' || character == '"') text.append('\\')
        text.append(character)
      }
      return text.append('"').toString()
    }
  }
}
