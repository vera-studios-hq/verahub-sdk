package io.verahub.sdk

/** The VeraHub deployment a client talks to. Its user tokens must come from the same one. */
public class VeraHubEnvironment
private constructor(
  /** The address of the publisher API, without a trailing `/`. */
  public val baseUrl: String,
) {
  override fun equals(other: Any?): Boolean =
    other is VeraHubEnvironment && other.baseUrl == baseUrl

  override fun hashCode(): Int = baseUrl.hashCode()

  override fun toString(): String = "VeraHubEnvironment($baseUrl)"

  public companion object {
    /** The deployment your users' apps use. */
    @JvmField
    public val production: VeraHubEnvironment =
      VeraHubEnvironment("https://publisher-api.verahub.io")

    /**
     * The deployment to build and test against, with a test catalogue whose codes work at no shop.
     */
    @JvmField
    public val sandbox: VeraHubEnvironment =
      VeraHubEnvironment("https://publisher-api.sandbox.verahub.io")

    /**
     * Another deployment, by the address of its publisher API, such as
     * `https://publisher-api.dev.verahub.io`.
     */
    @JvmStatic
    public fun custom(baseUrl: String): VeraHubEnvironment =
      VeraHubEnvironment(baseUrl.trimEnd('/'))
  }
}

/**
 * How much the SDK writes to Logcat, under the tag `VeraHub`. Logs never contain a token or a code.
 */
public enum class VeraHubLogLevel {
  OFF,

  /** Failed requests and dropped views. */
  ERROR,

  /** Also every request and its outcome. */
  INFO,

  /** Also offer view timing and the event queue. */
  DEBUG,
}
