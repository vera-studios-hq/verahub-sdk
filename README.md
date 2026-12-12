# VeraHub SDKs

The SDKs for apps that show VeraHub offers: Swift for iOS and Kotlin for Android, with TypeScript
to follow in this repository.

> **Preview.** Versions `0.x` follow the publisher API while it is being built, and can change
> between minor versions. Routes not built yet answer `501`.

## Swift

iOS 15 or later, Xcode 16 or later. No third-party dependencies, and nothing written to disk.

### Add the package

In Xcode, **File › Add Package Dependencies…**, enter
`https://github.com/vera-studios-hq/verahub-sdk`, choose the dependency rule **Up to Next Minor
Version**, and add:

- `VeraHub` to your app target;
- `VeraHubPreview`, sample data for building screens without a backend, where you build and
  preview them. It does not belong in the app you release.

With `Package.swift`:

```swift
.package(url: "https://github.com/vera-studios-hq/verahub-sdk", .upToNextMinor(from: "0.2.0")),
```

A version rule needs a [release](https://github.com/vera-studios-hq/verahub-sdk/releases). Before
there is one, or to use a commit that is in none, pin the commit's full hash: in Xcode the
dependency rule **Commit**; in `Package.swift`:

```swift
.package(url: "https://github.com/vera-studios-hq/verahub-sdk", revision: "<full commit hash>"),
```

### Build a screen on sample data

In the module `VeraHubPreview`, `VeraHubPreviewServer` stands in for VeraHub: its `client` answers
from sample offers, categories, and coupon codes, with no network and no token. Its codes start
with `PREVIEW-` and work in no shop.

```swift
import SwiftUI
import VeraHub
import VeraHubPreview

struct OfferList: View {
  let client: VeraHubClient
  @State private var feed: PagedList<Offer>?
  @State private var offers: [Offer] = []

  var body: some View {
    List(offers) { offer in
      VStack(alignment: .leading) {
        Text(offer.brand.name).font(.headline)
        Text(offer.valueText)
        Text(offer.title)
      }
      .onAppear { client.offerBecameVisible(offer) }
      .onDisappear { client.offerBecameHidden(offer) }
    }
    .task { await loadFirstPage() }
    .refreshable { await loadFirstPage() }
  }

  private func loadFirstPage() async {
    let feed = client.offers()
    self.feed = feed
    offers = (try? await feed.loadNext()) ?? []
  }
}

#Preview {
  OfferList(client: VeraHubPreviewServer(benefitKinds: [.coupon]).client)
}
```

`onAppear` stands in for your own visibility detection here: report an offer visible when at
least half of it is on screen, and hidden when less than half is.

Reveals answer as on a deployment. The sample user holds a code of the first coupon of the sample
offer, and a new code for it comes later (its `nextRevealAt`): revealing it answers
`.revealed(code, created: false)` with the held code. The second coupon gives a new code,
`created: true`, which is the user's for good: revealing it again answers that code with
`created: false`.

To see your other states, pass options: `reveal: .unavailable(.soldOut)` answers every reveal of
a coupon the user holds no code of as unavailable, `reveal: .rateLimited(retryAfter: 30)` refuses
every reveal as too many in a short time ([Errors](#errors)), and `latency` sets the seconds each
answer takes. `sentViews` lists the offer views the client has sent.

### Create the client for a signed-in user

Your app never holds a VeraHub API key. Your backend asks VeraHub for a user token with its key
(`POST /v1/user-tokens`) and passes the `token` of VeraHub's answer to your app. The client asks
for it through a callback that gets the `userId` and returns that token as a `String`.

```swift
let client = VeraHubClient(
  environment: .sandbox,
  userId: user.id,
  benefitKinds: [.coupon],
  consent: Consent(analytics: user.allowsAnalytics, personalisation: user.allowsPersonalisation)
) { userId in
  try await myBackend.verahubToken(for: userId)
}
```

- `benefitKinds` states the kinds of benefit your screens show; today that is `.coupon`. There is
  no default: offers, their counts, and their details are computed from the kinds you state, so a
  kind a later SDK version adds reaches your app only once you state it and show it.
- Create one client per signed-in user and keep it. When the user signs out or another user
  signs in, call `client.signOut()` and create a new client.
- The client asks your callback for a token when it starts (it sends the consent then), when
  VeraHub says the token expired, and again, with growing pauses for its own background sends,
  after VeraHub refused a token or the callback failed. Every request names the `userId`, and
  VeraHub refuses a token of another user, so one user never sees another's codes.
- An error your callback throws is rethrown by the call that needed the token. A
  `CancellationError` it throws itself, such as on its own timeout, fails the call as
  `unexpected`, so the call does not end as cancelled. A value that cannot be a token, empty or
  with a character a header cannot carry (a trailing newline from a plain-text answer, say), is
  never sent: the call fails as `misconfigured` without the value in the error or the log. In both
  cases the next call asks the callback again, and the client's background sends pause as after
  any callback failure.
- Pass consent changes with `client.updateConsent(_:)`. Without analytics consent, no offer view
  leaves the device; a send under way stops at its next attempt when the consent is withdrawn or
  the user signs out.
- Use `.sandbox` while you build and test, `.production` in the app you release; the tokens must
  come from the same environment.

### Offers, categories, and the detail

```swift
let feed = client.offers(category: "sports-outdoors")    // a new feed load
let firstPage = try await feed.loadNext()
if await !feed.isComplete {
  let nextPage = try await feed.loadNext()               // the SDK keeps the cursor
}

let categories = try await client.categories()           // [CategorySummary]
let detail = try await client.offerDetail(for: offer)    // or offerDetail(offerId:) for a deep link

let carousel = client.offers(pageSize: 10)               // up to 10 per page instead of 50
```

When your list hands its detail screen only plain values, such as a route, state restoration, or
a screen that receives only the id, pass the offer's `feedId` with its id, so the open and its
click-outs are traced to the list:

```swift
let route = OfferRoute(offerId: offer.id, feedId: offer.feedId)   // your own route, plain strings
let detail = try await client.offerDetail(offerId: route.offerId, feedId: route.feedId)
```

`feedId` is opaque: store it as it is and do not parse it. VeraHub ignores one more than 24 hours
old; the detail still loads. It is `nil` for an offer not taken from a list, and
`offerDetail(offerId:)` without it is for an offer opened from elsewhere, such as a deep link or a
coupon code.

A `CategorySummary` has a `key` (what `offers(category:)` takes), a German `name`, and an
`offerCount`; hide a category with 0.

`offers` and `couponCodes` take a `pageSize` of 1 to 100; without one, a page holds up to 50. A
smaller size counts as 1, a larger one as 100, and every page of a list asks for its first
page's size.

Report each offer of a list with `offerBecameVisible(_:)` and `offerBecameHidden(_:)`. An offer
visible for one second counts as one view, once per feed load; the SDK keeps the timer, sends the
views in batches, and drops them when the user has not given analytics consent. When VeraHub or
the connection fails, it sends again after pauses growing from 5 seconds to 5 minutes; when VeraHub
refuses the consent or the views for good, it stops sending until the consent changes.

### Coupons and coupon codes

An offer carries its `coupons`. A coupon has a `title`, a `valueText`, its `conditions`, an
`endsAt`, a `clickOut`, and, while the user waits for a new code, `nextRevealAt`. The user gets a
code of a coupon by revealing it; a `CouponCode` is what one reveal gave them: the `code`, when
it was revealed and when it expires, its `clickOut`, the `coupon` it came from, and the `offer`
(its brand, and whether it is still listed).

Read a code to show it, and reveal only when the user asks for one. The offer's detail carries
the user's codes from that offer, newest first; `couponCodes()` lists all of them, expired ones
included, and `couponCode(couponCodeId:)` reads one:

```swift
let detail = try await client.offerDetail(for: offer)
let held = detail.couponCodes.first { $0.coupon.id == coupon.id }   // show it, if the user has one

switch try await client.reveal(coupon) {                 // when the user taps "Get code"
case .revealed(let couponCode, _):
  show(code: couponCode.code, clickOut: couponCode.clickOut)
case .unavailable(let reason):
  showUnavailable(reason)                                // soldOut, quotaReached, notAvailable, other
}

let couponCodes = client.couponCodes()                   // the user's codes, newest first
let firstCodes = try await couponCodes.loadNext()        // [CouponCode]
let one = try await client.couponCode(couponCodeId: storedId)
```

A reveal of a coupon the user holds a code of returns that code, `created: false`: a code they
keep for good, or their latest while they wait for a new one (`couponCode.coupon.nextRevealAt`).
So a repeated tap or a retry never gives a second code. Once the waiting period is over, though,
a reveal gives a new code: that is why a screen that only shows a code reads it instead.
`reveal(couponId:)` reveals by id, such as a coupon code's `coupon.id` once its `nextRevealAt`
has passed.

Every coupon and coupon code carries a click-out. Open its `url` unaltered in the system browser
or an in-app browser tab (`SFSafariViewController`), never in a web view. Do not store it: use the
one that comes with the offer or code each time you load it.

### Errors

Calls throw `VeraHubError`; branch on its `kind`:

| Kind                 | What happened                                                         |
| -------------------- | --------------------------------------------------------------------- |
| `noConnection`       | The device is offline.                                                |
| `serviceUnavailable` | VeraHub cannot answer now, also after retrying; see `retryAfter`.     |
| `rateLimited`        | Too many requests in a short time; try again after `retryAfter`.      |
| `signedOut`          | The client was signed out; create a new one.                          |
| `userDeleted`        | Your backend deleted the user at VeraHub; call `signOut()`.           |
| `userMismatch`       | The token callback returned a token of another user; nothing shown.   |
| `offerNotFound`      | The offer is no longer listed; reload.                                |
| `couponNotFound`     | No coupon has the id a reveal named; reload the offer.                |
| `couponCodeNotFound` | The user holds no coupon code with this id.                           |
| `listExpired`        | VeraHub can no longer continue the list; start a new one.             |
| `sdkUnsupported`     | This SDK version is no longer served; update it.                      |
| `misconfigured`      | An invalid `userId`, no benefit kinds, or an unusable token.          |
| `unexpected`         | An answer this SDK version does not understand; quote the request id. |

Its `message` is for developers; show users your own words. An error your token callback throws
is rethrown unchanged, except a cancellation of its own (`unexpected`). A reveal that gives no
code is a result, not an error.

A client whose user was deleted answers `userDeleted` until its token expires, within 60 minutes.
The next token your backend issues for that `userId`, to this client or a new one, starts a new
user at VeraHub without coupon codes.

The SDK waits out a `Retry-After` of up to 10 seconds itself. A longer one fails the call at once,
and the error's `retryAfter` says how many seconds to wait. After many reveals in a short time
the kind is `rateLimited` and the wait can be up to a minute, so tell the user when they can try
again.

To see what the SDK does, pass `logLevel: .info` (or `.debug`) and filter the console for the
subsystem `io.verahub.sdk`. Logs never contain a token or a code; they name each request by its
path, offer and coupon code ids included, so keep logging off in the app you release.

## Kotlin

Android 8.0 (API 26) or later, Kotlin 1.9 or later, Android Gradle plugin 8.7 or later. It depends
only on the Kotlin standard library, kotlinx.coroutines, and kotlinx.serialization, and writes
nothing to disk.

### Add the dependency

The artifacts `io.verahub:verahub-android` and `io.verahub:verahub-android-preview` are not on
Maven Central yet. Until they are, build them from a commit of this repository into your local
Maven repository, with a JDK 17 or later and the Android SDK:

```sh
kotlin/gradlew -p kotlin publishToMavenLocal
```

and add them to your app:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement { repositories { mavenLocal(); google(); mavenCentral() } }

// app/build.gradle.kts
dependencies {
  implementation("io.verahub:verahub-android:0.2.0")
  debugImplementation("io.verahub:verahub-android-preview:0.2.0")
}
```

`verahub-android-preview` is sample data for building screens without a backend; keep it out of
the app you release. The SDK's types are in the package `io.verahub.sdk`, the preview's in
`io.verahub.sdk.preview`.

### Build a screen on sample data

`VeraHubPreviewServer` stands in for VeraHub: its `client` answers from sample offers,
categories, and coupon codes, with no network and no token. Its codes start with `PREVIEW-` and
work in no shop.

```kotlin
@Composable
fun OfferList(client: VeraHubClient) {
  var offers by remember { mutableStateOf(emptyList<Offer>()) }
  LaunchedEffect(client) { offers = client.offers().loadNext() }
  LazyColumn {
    items(offers, key = { it.id }) { offer ->
      Column {
        Text(offer.brand.name, style = MaterialTheme.typography.titleMedium)
        Text(offer.valueText)
        Text(offer.title)
      }
      DisposableEffect(offer) {
        client.offerBecameVisible(offer)
        onDispose { client.offerBecameHidden(offer) }
      }
    }
  }
}

@Preview
@Composable
fun OfferListPreview() {
  val preview = remember { VeraHubPreviewServer(setOf(BenefitKind.COUPON)) }
  OfferList(preview.client)
}
```

The `DisposableEffect` stands in for your own visibility detection here: report an offer visible
when at least half of it is on screen, and hidden when less than half is.

Reveals answer as on a deployment: revealing the sample user's held coupon answers
`RevealResult.Revealed` with the held code and `created = false`; the other coupon gives a new
code, `created = true`, and revealing it again answers that code with `created = false`. To see
your other states, pass options:

```kotlin
val kinds = setOf(BenefitKind.COUPON)
VeraHubPreviewServer(
  kinds,
  reveal = VeraHubPreviewServer.RevealBehaviour.Unavailable(RevealUnavailableReason.SoldOut),
)
VeraHubPreviewServer(kinds, reveal = VeraHubPreviewServer.RevealBehaviour.RateLimited(30.seconds))
```

(`seconds` is `kotlin.time.Duration.Companion.seconds`), and `latency` for how long each answer
takes. `sentViews` lists the offer views the client has sent.

### Create the client for a signed-in user

As in Swift, your backend gets the user token with its API key (`POST /v1/user-tokens`), and the
client asks for it through a `suspend` callback that gets the `userId`:

```kotlin
val client = VeraHubClient(
  context,
  VeraHubEnvironment.sandbox,
  user.id,
  setOf(BenefitKind.COUPON),
  Consent(analytics = user.allowsAnalytics, personalisation = user.allowsPersonalisation),
) { userId ->
  myBackend.verahubToken(userId)
}
```

The client keeps the application context: it names your app's version to VeraHub and sends
queued offer views when the app goes to the background. Create one client per signed-in user and
call `client.signOut()` when they sign out or another user signs in. The rules of the Swift
client hold: the benefit kinds have no default, consent changes go to `updateConsent`, and
`.sandbox` is for building and testing.

### Offers, coupon codes, and errors

The calls are `suspend` functions and safe to call from the main thread; the token callback runs
on a background dispatcher of the client:

```kotlin
val feed = client.offers(category = "sports-outdoors")    // a new feed load
val firstPage = feed.loadNext()
if (!feed.isComplete) feed.loadNext()                     // the SDK keeps the cursor
val carousel = client.offers(pageSize = 10)               // up to 10 per page instead of 50

val categories = client.categories()                      // List<CategorySummary>
val detail = client.offerDetail(offer)                    // or offerDetail(offerId) for a deep link
val byId = client.offerDetail(route.offerId, route.feedId) // a route that kept id and feedId
val coupon = detail.offer.coupons.first()                 // its clickOut: open its url
val held = detail.couponCodes.firstOrNull { it.coupon.id == coupon.id } // show it, if there is one

when (val result = client.reveal(coupon)) {               // when the user taps "Get code"
  is RevealResult.Revealed -> show(result.couponCode.code, result.couponCode.clickOut)
  is RevealResult.Unavailable -> showUnavailable(result.reason)
}
val couponCodes = client.couponCodes().loadNext()         // List<CouponCode>, newest first
val one = client.couponCode(storedId)
```

A `CategorySummary` has a `key` (what `offers(category = …)` takes), a German `name`, and an
`offerCount`; hide a category with 0. Coupons and coupon codes are as in
[Swift](#coupons-and-coupon-codes): read a code to show it and reveal only when the user asks,
because a reveal after the waiting period gives a new code. When a navigation route or a
`SavedStateHandle` carries only plain values to the detail screen, keep the offer's `feedId` with
its id and pass both, as in Swift, so the open is traced to the list. `feedId` is opaque: store it
as it is and do not parse it. VeraHub ignores one more than 24 hours old; the detail still loads.
It is `null` for an offer not taken from a list.

Open a click-out's `url` unaltered in the system browser or a Custom Tab, never in a `WebView`.
Calls throw `VeraHubException`; branch on its `kind`, which has the kinds of the
[Swift table](#errors) (`VeraHubException.Kind.NO_CONNECTION`, `RATE_LIMITED`, …) and can gain
new ones in a minor version, so keep an `else` branch. `retryAfter` is a `Duration`. An exception
your token callback throws is rethrown unchanged; a cancellation it throws itself, such as its
own `withTimeout`, fails the call as `UNEXPECTED`. A callback that returns an empty value, or one
with characters a token cannot have (a trailing newline), fails the call as `MISCONFIGURED`,
without the value in the exception or the log. In both cases the client asks the callback again
for the next call, and its background sends pause as after any callback failure. Pass
`logLevel = VeraHubLogLevel.INFO` to see what the SDK does in Logcat under the tag `VeraHub`; as
in Swift, keep it off in the app you release.

## Versions

The SDKs use semantic versioning. Swift releases are tagged `x.y.z`; the other SDKs' tags carry a
prefix (`android-x.y.z`), which Swift Package Manager ignores. Each release was built against the
publisher API specification in [`spec/publisher.json`](spec/publisher.json) at its tag, which its
release notes link.

## Licence

MIT, see [LICENSE](LICENSE).
