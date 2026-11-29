// An app on the oldest Kotlin and Android Gradle plugin the SDK supports, built against the SDK's
// artifacts from the local Maven repository (`kotlin/gradlew -p kotlin publishToMavenLocal`), as an
// app adds them. CI builds it; it is not part of the SDK's build.
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }

dependencyResolutionManagement { repositories { mavenLocal(); google(); mavenCentral() } }

rootProject.name = "host-check"

include(":app")
