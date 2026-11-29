plugins { id("verahub.android-library") }

description = "The VeraHub SDK for Android: offers, coupons, and offer views for one end user."

android { namespace = "io.verahub.sdk" }

dependencies {
  api(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
}
