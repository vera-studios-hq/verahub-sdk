import Foundation

/// The error the client's calls throw. Branch on ``kind``; show users your own words, not
/// ``message``, which is for developers.
///
/// A reveal that does not give the user a coupon code is not an error: it is a ``RevealResult``.
/// An error thrown by your token callback is rethrown unchanged by the call that needed the token,
/// except a `CancellationError` of its own, which is ``Kind/unexpected``; the client calls the
/// callback again for a later call, and, after growing pauses, for its own background sends.
public struct VeraHubError: Error, Sendable, CustomStringConvertible {
  /// What went wrong, as a value to branch on. New kinds can be added in a minor version.
  public struct Kind: Sendable, Hashable, CustomStringConvertible {
    let name: String

    /// The device has no connection to the internet. Try again once it has.
    public static let noConnection = Kind(name: "noConnection")
    /// VeraHub cannot answer right now, also after retrying. Try again later, after
    /// ``VeraHubError/retryAfter`` when it is set.
    public static let serviceUnavailable = Kind(name: "serviceUnavailable")
    /// VeraHub is limiting requests, such as reveals tapped many times in a short time. Try
    /// again after ``VeraHubError/retryAfter``. A token VeraHub refuses again and again is
    /// limited too; the message says so.
    public static let rateLimited = Kind(name: "rateLimited")
    /// The client was signed out with ``VeraHubClient/signOut()``. Create a new one.
    public static let signedOut = Kind(name: "signedOut")
    /// The user no longer exists at VeraHub: your backend deleted them. Create a new client
    /// once your backend has a token for them again.
    public static let userDeleted = Kind(name: "userDeleted")
    /// The token your callback returned belongs to another user than the client's `userId`.
    /// Nothing was shown; the next call asks your callback for a token again.
    public static let userMismatch = Kind(name: "userMismatch")
    /// The offer is no longer listed for the user. Reload the list.
    public static let offerNotFound = Kind(name: "offerNotFound")
    /// No coupon has the id a reveal named. Reload the offer. A coupon that exists but cannot be
    /// revealed now is a ``RevealResult/unavailable(_:)`` instead.
    public static let couponNotFound = Kind(name: "couponNotFound")
    /// The user holds no coupon code with the id passed to
    /// ``VeraHubClient/couponCode(couponCodeId:)``.
    public static let couponCodeNotFound = Kind(name: "couponCodeNotFound")
    /// VeraHub can no longer continue this list. Start a new one with
    /// ``VeraHubClient/offers(category:pageSize:)`` or ``VeraHubClient/couponCodes(pageSize:)``.
    public static let listExpired = Kind(name: "listExpired")
    /// This SDK version is no longer served. Update the app's VeraHub SDK.
    public static let sdkUnsupported = Kind(name: "sdkUnsupported")
    /// The client is set up wrongly: an invalid `userId`, no benefit kinds stated, a token
    /// callback that returns an empty value or one with characters a token cannot have, or tokens
    /// VeraHub refuses, such as tokens of another environment. The message says which.
    public static let misconfigured = Kind(name: "misconfigured")
    /// VeraHub answered something this SDK version does not understand, or the request failed in
    /// a way no retry can pass, such as a token callback that threw a `CancellationError` of its
    /// own (its own timeout) while the call was not cancelled. Quote the request id, if there is
    /// one, when reporting it.
    public static let unexpected = Kind(name: "unexpected")

    public var description: String { name }
  }

  public let kind: Kind
  /// What happened and what to do, in English, for developers.
  public let message: String
  /// The id of the request VeraHub answered, to quote when reporting a problem.
  public let requestId: String?
  /// The HTTP status VeraHub answered with, if it answered.
  public let status: Int?
  /// The problem code VeraHub answered with, if any.
  public let problemCode: String?
  /// How many seconds VeraHub asked to wait before trying again, if its last answer named a
  /// wait (at most a day): after too many reveals in a short time, it can be up to a minute.
  public let retryAfter: TimeInterval?
  /// Whether the token callback returned a value that cannot be a token, which pauses the
  /// client's background sends as a callback failure does.
  let badToken: Bool

  init(
    _ kind: Kind, _ message: String, requestId: String? = nil, status: Int? = nil,
    problemCode: String? = nil, retryAfter: TimeInterval? = nil, badToken: Bool = false
  ) {
    self.badToken = badToken
    self.kind = kind
    self.message = message
    self.requestId = requestId
    self.status = status
    self.problemCode = problemCode
    self.retryAfter = retryAfter
  }

  public var description: String {
    var text = "VeraHubError.\(kind): \(message)"
    if let status { text += " (status \(status)" + (problemCode.map { ", \($0)" } ?? "") + ")" }
    if let retryAfter { text += " (retry after \(Int(retryAfter)) s)" }
    if let requestId { text += " [request \(requestId)]" }
    return text
  }
}

extension VeraHubError: LocalizedError {
  public var errorDescription: String? { description }
}
