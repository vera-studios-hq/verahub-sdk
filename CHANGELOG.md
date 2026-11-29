# Changelog

Each version was built against the publisher API specification in `spec/publisher.json` at its
tag; its release notes link it.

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
