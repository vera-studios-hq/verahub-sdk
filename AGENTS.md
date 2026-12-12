# VeraHub SDKs — agent and contributor guide

What the SDKs are: [README.md](README.md). This file covers how they are built.

## Layout

- The Swift package sits at the root (`Package.swift`, `Sources/`, `Tests/`), because Swift
  Package Manager reads the manifest there. The Kotlin SDK is the Gradle build in `kotlin/`
  (`verahub-android`, `verahub-android-preview`, and `buildSrc` with the settings they share);
  the TypeScript SDK goes to `js/`. Each is ported from the Swift SDK against the same fixtures,
  and a change of behaviour lands in every SDK that has it.
- `spec/publisher.json`: the publisher spec the SDKs are built against, copied from a
  deployment's public URL. `spec/source.json` names the VeraHub commit it came from, for
  maintainers only: publishers cannot open VeraHub's repository, so release notes link
  `spec/publisher.json` at the release's tag.
- `fixtures/`: JSON taken from the spec's examples, which every SDK must parse: `responses/`
  (`<operationId>.<status>.json`), `requests/` (`<operationId>.json`), and `problems/`
  (`<code>.json`). Never edit them by hand.

## The spec and the fixtures

- `scripts/sync-spec <commit> [<spec URL>]` copies the spec, records the commit, and rewrites the
  fixtures and their copies in the preview modules (`Sources/VeraHubPreview/Fixtures.swift` and
  the Kotlin preview's `Fixtures.kt`). The
  default URL is the development deployment, which serves the newest spec.
- `scripts/fixtures --check` fails when the fixtures and the spec differ; CI runs it.
- Build against what the spec states. A route the deployment has not built answers `501`; the
  tests against a deployment pass with a note for it only while the spec still documents that
  `501`, and fail once it drops it.

## Rules for every SDK

- Hand-written, with its own public types; the HTTP and JSON layer is internal, so it can be
  replaced without changing what apps see. Swift has no third-party dependency; Kotlin depends
  only on the standard library, kotlinx.coroutines, and kotlinx.serialization (its JSON tree, no
  compiler plugin), at the lowest versions it builds with, which
  `scripts/check-kotlin-dependencies` checks on the published artifacts.
- The Kotlin SDK needs Android 8.0 (API 26): its public types use `java.time` (`Instant`), which
  older Android has only when the app turns on core library desugaring. Lowering it means
  public types that do not need `java.time`.
- Nothing on disk: no identifiers, events, or response cache. Storage would need publishers to be
  told first. Kotlin's `HttpURLConnection` cannot opt out of a `CookieHandler` the app installs
  for the whole process; VeraHub's API sets no cookies.
- The `VeraHub-Client` header carries exactly `sdk`, `os`, `app`, `build`, `device`, `locale`, and
  `tz`, as ASCII strings of at most 128 characters. A new value is announced to publishers before
  an SDK sends it.
- Every `/v1/me` request sends `VeraHub-Expected-User` with the client's `userId`. Every request
  carries `VeraHub-Benefit-Kinds` with the kinds the app stated when it created the client: there
  is no default, and none stated fails every call as misconfigured without a request. The SDK
  never states a kind for the app.
- Requests carry only the query parameters and fields the spec names, and leave an optional field
  out instead of sending `null`; the API refuses unknown ones with `400`. The tests' fake API
  checks every request against `spec/publisher.json`.
- The token is refreshed only after `401` `user-token-expired`, once per request, with one call
  of the callback for concurrent requests. A signed-out client returns nothing, also for answers
  that arrive after the sign-out.
- Transient answers (`429`, `500`, `502`, `503`, `504`, a timeout, a lost connection) are retried
  up to three attempts; `Retry-After` is honoured up to 10 seconds, and a longer one fails the
  call with the wait in the error's `retryAfter` (`VeraHubError`, `VeraHubException`; a reveal's
  can be up to 60 seconds); a `429` is the kind `rateLimited` (`RATE_LIMITED` in Kotlin).
- Offer views: one second at least half visible, once per feed load and offer, only with
  analytics consent and after the consent was sent; never for an offer whose feed load the SDK
  did not list itself, such as a detail opened with an app-passed `feedId`; `sentAt` is stamped
  at each attempt. The queue is in memory, sent every 5 seconds, at 20 events, and when the app
  goes to the background; an event is dropped after 3 failed sends. The send when the app goes
  to the background runs in background time from Foundation's expiring activity
  (`ProcessInfo.performExpiringActivity`, so no UIKit), asked for only with views to send, and
  given back once: when the send is over, or when the time runs out, which cuts the send off and
  keeps its views queued. Android has no such grant without a dependency: the Kotlin SDK sends
  at once when the system reports the app's UI hidden (`onTrimMemory(TRIM_MEMORY_UI_HIDDEN)`).
  Views queued before analytics consent
  was withdrawn never leave, also when it is given again, and views of a feed load more than 23
  hours old are not counted or sent (the API takes them for 24 hours).
- Ids from outside (an offer id from a deep link) are one encoded path segment; an id no offer,
  coupon, or coupon code can have is `offerNotFound`, `couponNotFound`, or `couponCodeNotFound`
  without a request. A `feedId` the app passes with an offer id is left
  out when it is empty or longer than 64 code points, as VeraHub counts them, instead of failing
  the call. One list item the SDK cannot read is skipped and logged, not a failed page.
- Background sends (consent, events) recheck before every attempt, and abandon it when the client
  signed out, the analytics consent is withdrawn (events), or a newer consent exists (consent).
  After a transient failure or a refused token they pause for 5 seconds, doubling to 5 minutes
  (at least the `Retry-After`) until a send succeeds or the consent changes; after a permanent
  refusal (other 4xx) they stop, and drop the queue, until the consent changes.
- Logs are off by default and never contain a token, a code, or the `userId`. A request is named
  by its method and its API path, offer and coupon code ids included, never by its query.

## Commands

- `scripts/check`: the quality gate, as CI runs it (fixtures, shellcheck,
  `swift format lint --strict`, a build with warnings as errors, the tests). Without Swift on
  `PATH` it runs in the official Swift image with Podman or Docker. Run it before every commit.
  `scripts/check swift` or `scripts/check kotlin` checks one SDK. Kotlin needs a JDK 17 or later
  and `ANDROID_HOME`; its Gradle `check` runs ktfmt, Android lint, and the tests on the JVM, on
  virtual time. `kotlin/host-check` is an app on the oldest Kotlin (1.9) and Android Gradle
  plugin (8.7) the README names, which CI builds against the published artifacts; raise them
  there and in the README together.
- `swift test --filter <Suite>/<test>`: one test;
  `kotlin/gradlew -p kotlin :verahub-android:testDebugUnitTest --tests '<Class>.<test>'` in
  Kotlin.
- Untested: CI runs the tests on Linux and macOS 15 only, so the iOS 15 to 17 Foundation (date
  parsing, `URL` strictness) is compiled for but never executed. The background time is tested
  on a stand-in for `performExpiringActivity`: whether iOS grants it at the background transition,
  and how long, is not tested and needs a check on a device; tvOS and visionOS are not built.
  The Kotlin SDK runs its tests on the JVM: the Android parts (Logcat, the app's version, the
  background report) are compiled and linted but not run, and its transport runs on the JDK's
  `HttpURLConnection`, never on Android's, which is another implementation. Whether the send at
  the background transition finishes before Android freezes the cached app, and how Android's
  `HttpURLConnection` answers a refused token on a request with a body, need a check on a
  device.
- Tests against a deployment: set `VERAHUB_API_URL` and `VERAHUB_API_KEY` (a publisher API key of
  a test app there) and run `swift test --filter VeraHubIntegrationTests`, or in Kotlin the class
  `io.verahub.sdk.DeploymentTest` (skipped without them). CI runs them against
  the development deployment, whose seeded test app's key is public on purpose, and against the
  sandbox with the `VERAHUB_SANDBOX_API_KEY` secret; without it, only a pull request passes (forks
  get no secrets). The catalogue test makes a new end user per run and deletes it, so runs never
  share its reveal limit; each run takes one unique code of the seeded pool per deployment.
- `scripts/check-prefixed-tags`: proves Swift Package Manager ignores tags such as
  `android-1.4.2`; CI runs it with Xcode's toolchain.

## Versions and releases

- Semantic versioning, `0.x` while the API is in preview. The SDKs share major and minor versions,
  so a version means the same features on every platform; patch versions run per platform.
- A new benefit kind lands in a minor version: it reaches only apps that state it, so apps
  compile and behave unchanged.
- Swift tags are bare (`0.1.0`); the other SDKs' tags carry a prefix (`android-1.4.2`,
  `js-1.4.2`). Swift Package Manager ignores tags that are not semantic versions: checked with
  Swift 6.4.2 on Linux, and by CI with Xcode on every run.
- A Swift release: set `VeraHubClient.sdkVersion`, add the version's section to `CHANGELOG.md`,
  merge, then run the Release workflow on `main` with the version. It checks both, that the tag
  is new, and that CI passed on the commit, tags it, and publishes the release with notes linking
  the spec at the tag.
- The Kotlin SDK's version is `verahub.version` in `kotlin/gradle.properties`, which the artifacts
  carry, and `VeraHubClient.SDK_VERSION`, which it names to VeraHub; a test keeps them equal. Its
  release to Maven Central is not set up yet: until then the artifacts are built into a local
  Maven repository (README).
- The version's section of `CHANGELOG.md` becomes its release notes, with wrapped lines joined. It
  is written for publishers and never refers to VeraHub's repository (an issue, a pull request, a
  commit); the Release workflow refuses notes that do. Code in it is fenced.

## What the repository enforces

- `main` takes changes only through pull requests whose `required` check passed (the CI job that
  needs every other job); no one pushes to it directly, force-pushes, or deletes it. That a
  change was reviewed is a convention (agent reviews, `AGENTS.md`), not enforced: a pull request
  needs no approval.
- The Release workflow's job runs in the `release` environment. Each run waits for the
  operator's approval, and the environment accepts runs on `main` only, so a branch with its own
  copy of the workflow cannot release. It releases only a commit whose CI run from its push to
  `main` passed.
- Tags: only the GitHub App `verahub-sdk-release` (installed on this repository only, with
  contents write) may create one. The Release workflow gets its token from the environment's
  `RELEASE_APP_CLIENT_ID` variable and `RELEASE_APP_PRIVATE_KEY` secret, just before it tags. No
  one may move or delete a tag. Releases are immutable: a published release's tag and assets
  never change, and a version once released is never released again, also after deleting it.
- A run drafts the release, tags, then publishes the draft. A run that failed before the tag
  leaves a draft to delete; one that failed after it leaves a tag that stays and a draft the
  operator publishes (`gh release edit <version> --draft=false --verify-tag`).
- Not enforced:
  - Agents work with the operator's GitHub account, which is the release reviewer and an
    administrator, so nothing technical stops an agent from approving a release run: agents
    never approve one.
  - Administrators can change these settings; a change is shown to the operator before it is
    made.
- Every secret of an environment reaches every job in it. A job that runs build code (Gradle,
  npm) never uses `release`, so the app key cannot leak through a build dependency.
