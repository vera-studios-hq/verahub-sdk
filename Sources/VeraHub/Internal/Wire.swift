import Foundation

// The JSON of the publisher API, kept apart from the public types so this layer can change, or be
// generated, without changing what apps see. Unknown fields are ignored; requests carry only the
// fields the spec names, and leave an optional field out rather than sending null.

struct WireImage: Decodable {
  let url: URL
  let width: Int
  let height: Int

  var model: RemoteImage { RemoteImage(url: url, width: width, height: height) }
}

struct WireBrand: Decodable {
  let name: String
  let logo: WireImage
  let logoWide: WireImage?

  private enum CodingKeys: String, CodingKey { case name, logo, logoWide }

  init(from decoder: any Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    name = try container.decode(String.self, forKey: .name)
    logo = try container.decode(WireImage.self, forKey: .logo)
    // An optional image this device cannot read is left out, as if it had none.
    logoWide = (try? container.decodeIfPresent(WireImage.self, forKey: .logoWide)) ?? nil
  }

  var model: Brand { Brand(name: name, logo: logo.model, logoWide: logoWide?.model) }
}

struct WireOfferImages: Decodable {
  let wide: WireImage
  let square: WireImage
  let tall: WireImage

  var model: OfferImages { OfferImages(wide: wide.model, square: square.model, tall: tall.model) }
}

struct WireOfferCategory: Decodable {
  let key: String
  let name: String
}

struct WireClickOut: Decodable {
  let url: URL

  var model: ClickOut { ClickOut(url: url) }
}

struct WireCoupon: Decodable {
  let id: String
  let title: String
  let valueText: String
  let conditions: String?
  let endsAt: Date?
  let nextRevealAt: Date?
  let clickOut: WireClickOut

  func model(feed: FeedLoad?) -> Coupon {
    Coupon(
      id: id, title: title, valueText: valueText, conditions: conditions, endsAt: endsAt,
      nextRevealAt: nextRevealAt, clickOut: clickOut.model, feed: feed)
  }
}

/// An offer, in the list and as the detail's own fields.
struct WireOffer: Decodable {
  let id: String
  let brand: WireBrand
  let valueText: String
  let title: String
  let subline: String?
  let description: String
  let images: WireOfferImages
  let categories: [WireOfferCategory]
  let coupons: [Lossy<WireCoupon>]

  func model(feed: FeedLoad?, log: Log) -> Offer {
    Offer(
      id: id, brand: brand.model, valueText: valueText, title: title, subline: subline,
      description: description, images: images.model,
      categories: categories.map { OfferCategory(key: $0.key, name: $0.name) },
      coupons: coupons.readable("an offer's coupons", log: log).map { $0.model(feed: feed) },
      feed: feed)
  }
}

/// One item of a list, or why this SDK version cannot read it: one unreadable item does not
/// fail its page.
struct Lossy<Item: Decodable>: Decodable {
  let item: Item?
  let failure: String?

  init(from decoder: any Decoder) throws {
    do {
      item = try Item(from: decoder)
      failure = nil
    } catch {
      item = nil
      failure = "\(error)"
    }
  }
}

extension Array {
  /// The items that could be read, logging those that could not.
  func readable<Item>(_ list: String, log: Log) -> [Item] where Element == Lossy<Item> {
    for failure in compactMap(\.failure) {
      log.error("Skipped an item of \(list) this SDK version cannot read: \(failure)")
    }
    return compactMap(\.item)
  }
}

struct WireOfferList: Decodable {
  let items: [Lossy<WireOffer>]
  let feedId: String
  let nextCursor: String?
}

struct WireCategory: Decodable {
  let key: String
  let name: String
  let offerCount: Int

  var model: CategorySummary { CategorySummary(key: key, name: name, offerCount: offerCount) }
}

struct WireCategoryList: Decodable {
  let items: [Lossy<WireCategory>]
}

struct WireOfferDetail: Decodable {
  let offer: WireOffer
  let couponCodes: [Lossy<WireCouponCode>]

  private enum CodingKeys: String, CodingKey { case couponCodes }

  init(from decoder: any Decoder) throws {
    // The detail is the offer's own fields with the user's coupon codes beside them.
    offer = try WireOffer(from: decoder)
    couponCodes = try decoder.container(keyedBy: CodingKeys.self)
      .decode([Lossy<WireCouponCode>].self, forKey: .couponCodes)
  }

  func model(feed: FeedLoad?, log: Log) -> OfferDetail {
    OfferDetail(
      offer: offer.model(feed: feed, log: log),
      couponCodes: couponCodes.readable("an offer's coupon codes", log: log).map(\.model))
  }
}

struct WireCouponCode: Decodable {
  struct Coupon: Decodable {
    let id: String
    let title: String
    let valueText: String
    let conditions: String?
    let endsAt: Date?
    let nextRevealAt: Date?
  }

  struct Offer: Decodable {
    let id: String
    let listed: Bool
    let brand: WireBrand
  }

  let id: String
  let code: String
  let revealedAt: Date
  let expiresAt: Date?
  let expired: Bool
  let clickOut: WireClickOut
  let coupon: Coupon
  let offer: Offer

  var model: CouponCode {
    CouponCode(
      id: id, code: code, revealedAt: revealedAt, expiresAt: expiresAt, isExpired: expired,
      clickOut: clickOut.model,
      coupon: CouponCodeCoupon(
        id: coupon.id, title: coupon.title, valueText: coupon.valueText,
        conditions: coupon.conditions, endsAt: coupon.endsAt, nextRevealAt: coupon.nextRevealAt),
      offer: CouponCodeOffer(id: offer.id, isListed: offer.listed, brand: offer.brand.model))
  }
}

struct WireCouponCodeList: Decodable {
  let items: [Lossy<WireCouponCode>]
  let nextCursor: String?
}

struct WireRevealCoupon: Encodable, Sendable {
  let couponId: String
  let feedId: String?
}

struct WireConsent: Codable, Sendable {
  let analytics: Bool
  let personalisation: Bool
}

struct WireSendEvents: Encodable, Sendable {
  let sentAt: Date
  let events: [WireClientEvent]
}

struct WireClientEvent: Encodable, Sendable {
  let id: String
  let name: String
  let occurredAt: Date
  let properties: [String: String]
}

extension RevealUnavailableReason {
  /// The reason a reveal's problem stands for, or `nil` for a problem that is an error.
  init?(_ problem: Problem) {
    guard problem.status == 409 else { return nil }
    switch problem.code {
    case "sold-out": self = .soldOut
    case "quota-reached": self = .quotaReached
    case "not-available": self = .notAvailable
    default: self = .other
    }
  }
}

struct WireProblem: Decodable {
  let code: String?
  let detail: String?
  let requestId: String?
}

enum JSON {
  static let decoder: JSONDecoder = {
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .custom { decoder in
      let container = try decoder.singleValueContainer()
      let text = try container.decode(String.self)
      guard let date = ISODate.parse(text) else {
        throw DecodingError.dataCorruptedError(
          in: container, debugDescription: "Not an RFC 3339 date-time: \(text)")
      }
      return date
    }
    return decoder
  }()

  static let encoder: JSONEncoder = {
    let encoder = JSONEncoder()
    encoder.dateEncodingStrategy = .custom { date, encoder in
      var container = encoder.singleValueContainer()
      try container.encode(ISODate.format(date))
    }
    encoder.outputFormatting = [.sortedKeys]
    return encoder
  }()
}

enum ISODate {
  private static let fractional = Date.ISO8601FormatStyle(includingFractionalSeconds: true)
  private static let whole = Date.ISO8601FormatStyle()

  static func parse(_ text: String) -> Date? {
    (try? fractional.parse(text)) ?? (try? whole.parse(text))
  }

  /// UTC with milliseconds, as the API writes dates.
  static func format(_ date: Date) -> String { fractional.format(date) }
}
