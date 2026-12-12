# Changelog

Each version was built against the publisher API specification in `spec/publisher.json` at its
tag; its release notes link it.

## 0.2.0

Coupons and coupon codes replace benefits and holdings, and the app states the benefit kinds it
shows. This version breaks code written for 0.1.0.

- Breaking: the client takes `benefitKinds`, the kinds your screens show (`[.coupon]`), with no
  default. Every request sends them, and offers, their counts, and their details are computed
  from them, so a kind a later version adds reaches your app only once you state it. A kind can
  no longer be made from a string: state the kinds the SDK names, such as `.coupon`.
- Breaking: an offer carries its `coupons`, and its detail the user's `couponCodes` from it. A
  `CouponCode` is what one reveal gave the user: the code, its expiry, its click-out, the coupon
  it came from, and the offer. `Benefit`, `BenefitForUser`, `Holding`, `HoldingEntry`, and the
  types around them are gone.
- Breaking: `reveal(_:)` takes a `Coupon`, and `reveal(couponId:)` an id. It returns
  `.revealed(couponCode, created:)`, `created` being `false` when the user held the code already
  (also while they wait for a new one), or `.unavailable` with `soldOut`, `quotaReached`,
  `notAvailable`, or `other`. The results `alreadyHeld` and `cooldown` and the reason
  `limitReached` are gone. A coupon id no coupon has throws the new kind `couponNotFound`
  instead of `offerNotFound`.
- Breaking: `couponCodes(pageSize:)` lists the user's coupon codes, newest first, and
  `couponCode(couponCodeId:)` reads one (`couponCodeNotFound` for one the user does not hold);
  `holdings()` is gone. Read a code to show it, and reveal only when the user asks for one: a
  reveal after the waiting period gives a new code.
- Breaking: the preview client comes from `VeraHubPreviewServer` (formerly the class
  `VeraHubPreview`, now only its module's name), which takes the benefit kinds too:
  `VeraHubPreviewServer(benefitKinds: [.coupon]).client`.
- The detail of an offer from a list can be opened by its id and the list's `feedId`
  (`offerDetail(offerId:feedId:)`), for a detail screen that gets only plain values, so the open
  is traced to the list.
- A token callback that returns an empty value or one with a character a header cannot carry
  fails the call as `misconfigured` without sending it, and one that throws a cancellation of its
  own fails the call as `unexpected`. Either way the next call asks the callback again, and the
  client's background sends pause as after any callback failure.
- The log names each request by the path it was sent to.
- The Kotlin SDK for Android has the same features at this version; until it is on Maven Central,
  build it from the release's tag (README).

## 0.1.0

The first preview of the Swift SDK, to build screens on sample data.

- `VeraHubClient` for one end user: offers by feed load and category, categories, the offer
  detail, coupon reveal with its result, and holdings, each list paged by the SDK. The detail of
  an offer from a list names its feed load, so the app does not carry the `feedId`. The offer
  list and the holdings take a page size.
- The user token from your callback, refreshed once when it expires; every request names the
  user, so a token of another user is refused.
- Offer views from `offerBecameVisible(_:)` and `offerBecameHidden(_:)`, with consent. Views
  still queued when the app goes to the background are sent in the background time iOS grants.
- Errors name the wait VeraHub asked for (`retryAfter`). Too many requests in a short time, such
  as reveals, are the kind `rateLimited`.
- `VeraHubPreview`: a client on sample data, with no network and no backend.
