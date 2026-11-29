package io.verahub.sdk

/**
 * Marks the parts of the SDK that its preview module and tests use and apps do not: they can change
 * in any version.
 */
@RequiresOptIn(
  message = "Internal to the VeraHub SDK; it can change in any version.",
  level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
  AnnotationTarget.CLASS,
  AnnotationTarget.CONSTRUCTOR,
  AnnotationTarget.FUNCTION,
  AnnotationTarget.PROPERTY,
)
public annotation class InternalVeraHubApi
