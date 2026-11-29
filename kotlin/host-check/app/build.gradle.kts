plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

android {
  namespace = "com.example.host"
  compileSdk = 34
  defaultConfig {
    minSdk = 26
    targetSdk = 34
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val sdkVersion: String = file("../../gradle.properties").readLines()
  .first { it.startsWith("verahub.version=") }.substringAfter("=")

dependencies {
  implementation("io.verahub:verahub-android:$sdkVersion")
  implementation("io.verahub:verahub-android-preview:$sdkVersion")
}
