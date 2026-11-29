plugins { id("verahub.android-library") }

description =
  "A VeraHub client on sample data, with no network and no backend, for previews and tests."

android { namespace = "io.verahub.sdk.preview" }

dependencies {
  api(project(":verahub-android"))
  implementation(libs.kotlinx.serialization.json)
}
