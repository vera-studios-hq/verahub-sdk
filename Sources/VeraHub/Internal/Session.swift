import Foundation

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

/// One request of the publisher API, relative to the environment's address.
struct Endpoint: Sendable {
  var method: String
  var path: [String]
  var query: [URLQueryItem] = []
  /// The JSON body, written anew for each attempt, so a time in it is the attempt's.
  var body: (@Sendable () throws -> Data)?
  /// Asked before each attempt; when it says no, the request is abandoned with ``Abandoned``.
  var precondition: (@Sendable () -> Bool)?

  static func get(_ path: String..., query: [URLQueryItem] = []) -> Endpoint {
    Endpoint(method: "GET", path: path, query: query)
  }

  static func send<Body: Encodable & Sendable>(
    _ method: String, _ path: String..., body: @escaping @Sendable () -> Body
  ) -> Endpoint {
    Endpoint(method: method, path: path) { try JSON.encoder.encode(body()) }
  }

  static func post(_ path: String...) -> Endpoint {
    Endpoint(method: "POST", path: path)
  }

  /// This request, sent only while `condition` holds at each attempt.
  func only(if condition: @escaping @Sendable () -> Bool) -> Endpoint {
    var endpoint = self
    endpoint.precondition = condition
    return endpoint
  }

  /// The page sizes the API's lists take.
  static let pageSizes = 1...100

  /// `limit` for a chosen page size, kept in ``pageSizes``; none without one.
  static func limit(_ pageSize: Int?) -> [URLQueryItem] {
    guard let pageSize else { return [] }
    let size = min(max(pageSize, pageSizes.lowerBound), pageSizes.upperBound)
    return [URLQueryItem(name: "limit", value: String(size))]
  }
}

/// A successful answer of the API.
struct Received: Sendable {
  let body: Data
  let status: Int
}

/// Thrown when a request is not sent, or not sent again, because its precondition no longer holds
/// or the client was signed out. It is neither a failure nor a problem of the API.
struct Abandoned: Error {}

/// A problem the API answered with, after the session's retries.
struct Problem: Error, Sendable {
  let status: Int
  let code: String?
  let detail: String?
  let requestId: String?
  let retryAfter: Double?
}

/// Sends requests for one end user: the token, the three VeraHub headers, retries of transient
/// failures, one refresh after `user-token-expired`, and the problems the API answers with.
final class Session: Sendable {
  let userId: String
  let log: Log
  let clock: any SDKClock
  /// `VeraHub-Benefit-Kinds`: the kinds the app stated, sorted; `nil` when it stated none.
  private let benefitKinds: String?
  private let baseURL: URL
  private let transport: any Transport
  private let context: ClientContext
  private let tokens: TokenProvider
  private let ended = Locked(false)

  /// Attempts per request when the API or the connection fails in a way that can pass.
  static let attempts = 3
  /// The longest `Retry-After` the session waits for itself; a longer one fails the request.
  static let longestWait = 10.0

  init(
    environment: VeraHubEnvironment, userId: String, benefitKinds: Set<BenefitKind>,
    token: @escaping TokenProvider.Callback, transport: any Transport, clock: any SDKClock,
    context: ClientContext, log: Log
  ) {
    baseURL = environment.baseURL
    self.benefitKinds =
      benefitKinds.isEmpty ? nil : benefitKinds.map(\.rawValue).sorted().joined(separator: ",")
    self.userId = userId
    self.transport = transport
    self.clock = clock
    self.context = context
    self.log = log
    tokens = TokenProvider(userId: userId, callback: token)
  }

  var isEnded: Bool { ended.withLock { $0 } }

  /// Refuses every request from now on, also those still waiting for their answer.
  func markEnded() {
    ended.withLock { $0 = true }
  }

  func end() async {
    markEnded()
    await tokens.dropAll()
  }

  /// The decoded answer, or the ``VeraHubError`` for a problem.
  func decode<Answer: Decodable>(_ type: Answer.Type, _ endpoint: Endpoint) async throws -> Answer {
    try decoded(Answer.self, from: try await data(endpoint), endpoint)
  }

  /// The decoded answer and its status, or the problem the API answered with, for a call that
  /// handles some problems itself; other failures throw a ``VeraHubError``.
  func decodeOrProblem<Answer: Decodable>(_ type: Answer.Type, _ endpoint: Endpoint) async throws
    -> Result<(Answer, status: Int), Problem>
  {
    do {
      let answer = try await answerOrProblem(endpoint)
      return .success((try decoded(Answer.self, from: answer.body, endpoint), answer.status))
    } catch let problem as Problem {
      return .failure(problem)
    }
  }

  /// The answer's body, or the ``VeraHubError`` for a problem.
  func data(_ endpoint: Endpoint) async throws -> Data {
    do {
      return try await dataOrProblem(endpoint)
    } catch let problem as Problem {
      throw error(for: problem)
    }
  }

  /// The answer's body; throws a ``Problem`` the API answered with, a ``VeraHubError``, or
  /// ``Abandoned``.
  func dataOrProblem(_ endpoint: Endpoint) async throws -> Data {
    try await answerOrProblem(endpoint).body
  }

  private func decoded<Answer: Decodable>(
    _ type: Answer.Type, from data: Data, _ endpoint: Endpoint
  )
    throws -> Answer
  {
    do {
      return try JSON.decoder.decode(Answer.self, from: data)
    } catch {
      log.error("\(Self.logName(endpoint)): cannot read the answer: \(error)")
      throw VeraHubError(
        .unexpected, "VeraHub's answer does not match what this SDK version expects: \(error).")
    }
  }

  /// A successful answer; throws a ``Problem`` the API answered with, a ``VeraHubError``, or
  /// ``Abandoned``.
  private func answerOrProblem(_ endpoint: Endpoint) async throws -> Received {
    guard Self.isValidUserId(userId) else {
      throw VeraHubError(
        .misconfigured,
        "The userId must be 1 to 128 letters, digits, '.', '_', '~', or '-', starting with a letter or digit."
      )
    }
    guard let benefitKinds else {
      throw VeraHubError(
        .misconfigured,
        "State at least one benefit kind, such as .coupon, when creating the client.")
    }
    try checkNotEnded()
    var token = try await self.token { try await tokens.current() }
    var result = await send(endpoint, token: token, benefitKinds: benefitKinds)
    if case .failure(let problem as Problem) = result, problem.code == "user-token-expired" {
      log.info("The user token expired; asking the token callback for a new one.")
      try checkNotEnded()
      let stale = token
      token = try await self.token { try await tokens.refresh(replacing: stale) }
      result = await send(endpoint, token: token, benefitKinds: benefitKinds)
    }
    // A signed-out client shows nothing, also when its answer arrives later.
    try checkNotEnded()
    if case .failure(let problem as Problem) = result,
      ["user-token-expired", "user-token-invalid", "user-mismatch"].contains(problem.code)
    {
      await tokens.drop(token)
    }
    return try result.get()
  }

  /// A token from `get`. A callback call that signing out cancelled fails the request as signed
  /// out; a value that cannot be a token fails it without a request, and is dropped, so the next
  /// request asks the callback again.
  private func token(_ get: () async throws -> String) async throws -> String {
    let token: String
    do {
      token = try await get()
    } catch is CancellationError {
      try checkNotEnded()
      throw CancellationError()
    }
    // A header carries printable ASCII only; a value with a newline, say, is never sent.
    guard !token.isEmpty, token.unicodeScalars.allSatisfy({ (0x20...0x7E).contains($0.value) })
    else {
      await tokens.drop(token)
      throw VeraHubError(
        .misconfigured,
        "The token callback returned a value that cannot be a user token; return the token field of POST /v1/user-tokens unaltered.",
        badToken: true)
    }
    return token
  }

  private func checkNotEnded() throws {
    if isEnded {
      throw VeraHubError(.signedOut, "This client was signed out; create a new one for the user.")
    }
  }

  private func send(_ endpoint: Endpoint, token: String, benefitKinds: String) async -> Result<
    Received, any Error
  > {
    var request = URLRequest(url: url(endpoint))
    request.httpMethod = endpoint.method
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    if endpoint.body != nil {
      request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    request.setValue(userId, forHTTPHeaderField: "VeraHub-Expected-User")
    request.setValue(context.header, forHTTPHeaderField: "VeraHub-Client")
    request.setValue(benefitKinds, forHTTPHeaderField: "VeraHub-Benefit-Kinds")
    let name = Self.logName(endpoint)

    var attempt = 1
    while true {
      guard !isEnded, endpoint.precondition?() ?? true else {
        log.debug("\(name): not sent; it no longer applies.")
        return .failure(Abandoned())
      }
      let wait: Double
      do {
        request.httpBody = try endpoint.body?()
        let (data, response) = try await transport.send(request)
        let requestId = response.value(forHTTPHeaderField: "X-Request-Id")
        if (200..<300).contains(response.statusCode) {
          log.info("\(name): \(response.statusCode) [request \(requestId ?? "-")]")
          return .success(Received(body: data, status: response.statusCode))
        }
        let problem = Self.problem(data: data, response: response)
        log.info(
          "\(name): \(problem.status) \(problem.code ?? "") [request \(problem.requestId ?? "-")]")
        guard [429, 500, 502, 503, 504].contains(problem.status), attempt < Self.attempts else {
          return .failure(problem)
        }
        if let retryAfter = problem.retryAfter, retryAfter > Self.longestWait {
          return .failure(problem)
        }
        wait = problem.retryAfter ?? Self.backoff(attempt)
      } catch {
        if error is CancellationError || (error as? URLError)?.code == .cancelled {
          return .failure(CancellationError())
        }
        let urlError = error as? URLError
        log.info("\(name): \(urlError.map { "URLError \($0.code.rawValue)" } ?? "\(error)")")
        guard let urlError, [.timedOut, .networkConnectionLost].contains(urlError.code),
          attempt < Self.attempts
        else {
          return .failure(Self.connectionError(error))
        }
        wait = Self.backoff(attempt)
      }
      do {
        try await clock.sleep(seconds: wait)
      } catch {
        return .failure(CancellationError())
      }
      attempt += 1
    }
  }

  private func url(_ endpoint: Endpoint) -> URL {
    let base = baseURL.appendingPathComponent("v1").appendingPathComponent("me")
    guard var components = URLComponents(url: base, resolvingAgainstBaseURL: false) else {
      return base
    }
    components.percentEncodedPath += Self.encodedSegments(endpoint)
    if !endpoint.query.isEmpty {
      components.queryItems = endpoint.query
      // `+` would read as a space in a query value.
      components.percentEncodedQuery = components.percentEncodedQuery?
        .replacingOccurrences(of: "+", with: "%2B")
    }
    return components.url ?? base
  }

  /// How the log names a request: its method and API path, `/v1/me/…`, never its query.
  static func logName(_ endpoint: Endpoint) -> String {
    "\(endpoint.method) /v1/me\(encodedSegments(endpoint))"
  }

  /// The endpoint's path after `/v1/me`, each segment encoded as it is sent.
  private static func encodedSegments(_ endpoint: Endpoint) -> String {
    // Each segment is one path segment: a `/`, `?`, or `%` in an id is encoded, never a separator.
    endpoint.path.map {
      "/" + ($0.addingPercentEncoding(withAllowedCharacters: segmentCharacters) ?? "")
    }.joined()
  }

  /// The characters a path segment keeps unencoded (RFC 3986 `pchar` without `%`).
  private static let segmentCharacters: CharacterSet = {
    var characters = CharacterSet.urlPathAllowed
    characters.remove(charactersIn: "/%;")
    return characters
  }()

  static func backoff(_ attempt: Int) -> Double { attempt == 1 ? 0.5 : 1.5 }

  /// An id as a request names it: 1 to 64 characters and, in a path, not `.` or `..`, so an id
  /// from a deep link reaches no other route. Any other is one VeraHub does not have, thrown as
  /// `kind`.
  static func checkedId(_ id: String, _ kind: VeraHubError.Kind, inPath: Bool = true) throws
    -> String
  {
    guard (1...64).contains(id.unicodeScalars.count), !inPath || (id != "." && id != "..") else {
      throw VeraHubError(kind, "No \(kind.thing) has the id \"\(id.prefix(64))\".")
    }
    return id
  }

  static func isValidUserId(_ userId: String) -> Bool {
    let scalars = Array(userId.unicodeScalars)
    guard (1...128).contains(scalars.count) else { return false }
    func isAlphanumeric(_ scalar: Unicode.Scalar) -> Bool {
      ("a"..."z").contains(scalar) || ("A"..."Z").contains(scalar) || ("0"..."9").contains(scalar)
    }
    return isAlphanumeric(scalars[0])
      && scalars.allSatisfy { isAlphanumeric($0) || ".-_~".unicodeScalars.contains($0) }
  }

  private static func problem(data: Data, response: HTTPURLResponse) -> Problem {
    let wire = try? JSON.decoder.decode(WireProblem.self, from: data)
    return Problem(
      status: response.statusCode, code: wire?.code, detail: wire?.detail,
      requestId: wire?.requestId ?? response.value(forHTTPHeaderField: "X-Request-Id"),
      retryAfter: response.value(forHTTPHeaderField: "Retry-After").flatMap(retryAfter))
  }

  /// `Retry-After` in whole seconds, as the spec declares it, at most a day; any other form is
  /// ignored.
  private static func retryAfter(_ value: String) -> Double? {
    UInt(value.trimmingCharacters(in: .whitespaces)).map { Double(min($0, longestRetryAfter)) }
  }

  /// The longest `Retry-After` an error names; a longer one is taken as this.
  static let longestRetryAfter: UInt = 86_400

  private static func connectionError(_ error: any Error) -> VeraHubError {
    let offline: [URLError.Code] = [
      .notConnectedToInternet, .networkConnectionLost, .dataNotAllowed, .internationalRoamingOff,
      .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed, .timedOut,
    ]
    if let urlError = error as? URLError, offline.contains(urlError.code) {
      return VeraHubError(
        .noConnection, "VeraHub cannot be reached: \(urlError.localizedDescription)")
    }
    return VeraHubError(.unexpected, "The request failed: \(error.localizedDescription)")
  }

  /// The error a call throws for a problem it does not handle itself.
  func error(for problem: Problem) -> VeraHubError {
    let status = problem.status
    func make(_ kind: VeraHubError.Kind, _ message: String) -> VeraHubError {
      VeraHubError(
        kind, message, requestId: problem.requestId, status: status, problemCode: problem.code,
        retryAfter: problem.retryAfter)
    }
    switch problem.code {
    case "user-token-expired":
      return make(
        .misconfigured, "The token callback returned an expired token; it must return a fresh one.")
    case "user-token-invalid":
      return make(
        .misconfigured,
        "VeraHub refused the user token. Tokens must come from POST /v1/user-tokens of the client's environment."
      )
    case "user-not-found":
      return make(.userDeleted, "The user no longer exists at VeraHub: your backend deleted them.")
    case "user-mismatch":
      return make(
        .userMismatch,
        "The token callback returned a token of another user than \(userId); nothing was shown.")
    case "sdk-unsupported":
      return make(.sdkUnsupported, "This SDK version is no longer served; update the VeraHub SDK.")
    case "offer-not-found":
      return make(.offerNotFound, "The offer is no longer listed for the user.")
    case "coupon-not-found":
      return make(.couponNotFound, "No coupon has this id.")
    case "coupon-code-not-found":
      return make(.couponCodeNotFound, "The user holds no coupon code with this id.")
    case _ where status == 429:
      return make(
        .rateLimited,
        "VeraHub is limiting requests: \(problem.detail ?? "too many requests"). Try again later."
      )
    default:
      if status >= 500 {
        return make(.serviceUnavailable, "VeraHub cannot answer right now; try again later.")
      }
      return make(
        .unexpected,
        "VeraHub answered \(status)\(problem.code.map { " \($0)" } ?? ""): \(problem.detail ?? "no detail")."
      )
    }
  }
}

extension VeraHubError.Kind {
  /// What an id names, for a kind thrown for an id VeraHub does not have.
  fileprivate var thing: String {
    switch self {
    case .couponNotFound: "coupon"
    case .couponCodeNotFound: "coupon code"
    default: "offer"
    }
  }
}
