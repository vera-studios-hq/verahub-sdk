import Foundation

/// The publisher spec in `spec/publisher.json`, to check the requests the SDK sends: the API
/// refuses a query parameter or body field its operation does not define, a missing required
/// one or required header, and a value outside the schema.
///
/// It checks the schema keywords the spec's requests use, and the headers the operation names as
/// parameters. Not checked: `oneOf`, `const`, and type arrays (no request schema has them), and an
/// integer sent for a boolean (the SDK's encoder writes only `Bool` there; telling them apart
/// differs between Linux and Darwin).
struct Spec: @unchecked Sendable {
  static let publisher: Spec = {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
      .deletingLastPathComponent().deletingLastPathComponent()
    let data = try! Data(contentsOf: root.appendingPathComponent("spec/publisher.json"))
    return Spec(document: try! JSONSerialization.jsonObject(with: data) as! [String: Any])
  }()

  private let document: [String: Any]

  /// What the API would refuse in the request, one line each; empty when it conforms.
  func violations(
    method: String, rawPath: String, query: [String: [String]], headers: [String: String] = [:],
    body: Data?
  ) -> [String] {
    guard let (template, operation, pathValues) = self.operation(method, rawPath) else {
      return ["\(method) \(rawPath) is not in the spec"]
    }
    let name = "\(method) \(template)"
    var found: [String] = []
    let allParameters = (operation["parameters"] as? [Any] ?? []).map(resolved)
    for parameter in allParameters where parameter["in"] as? String == "path" {
      let key = parameter["name"] as! String
      found += check(pathValues[key] ?? "", resolved(parameter["schema"] ?? [:]), at: "path.\(key)")
        .map { "\(name): \($0)" }
    }
    let parameters = allParameters.filter { $0["in"] as? String == "query" }
    for (key, values) in query.sorted(by: { $0.key < $1.key }) {
      guard let parameter = parameters.first(where: { $0["name"] as? String == key }) else {
        found.append("\(name): query parameter \(key) is not in the spec")
        continue
      }
      let schema = resolved(parameter["schema"] ?? [:])
      let value: Any =
        schema["type"] as? String == "array"
        ? values : (values.count == 1 ? queryValue(values[0], schema) : values)
      found += check(value, schema, at: "query.\(key)").map { "\(name): \($0)" }
    }
    for parameter in parameters where parameter["required"] as? Bool == true {
      let key = parameter["name"] as! String
      if query[key] == nil { found.append("\(name): required query parameter \(key) is missing") }
    }
    let sentHeaders = Dictionary(headers.map { ($0.key.lowercased(), $0.value) }) { $1 }
    for parameter in allParameters where parameter["in"] as? String == "header" {
      let key = parameter["name"] as! String
      guard let value = sentHeaders[key.lowercased()] else {
        if parameter["required"] as? Bool == true {
          found.append("\(name): required header \(key) is missing")
        }
        continue
      }
      found += check(value, resolved(parameter["schema"] ?? [:]), at: "header.\(key)")
        .map { "\(name): \($0)" }
    }
    let content =
      (operation["requestBody"] as? [String: Any])?["content"] as? [String: Any]
    if let body, !body.isEmpty {
      guard let schema = (content?["application/json"] as? [String: Any])?["schema"] else {
        return found + ["\(name): sends a body the operation does not take"]
      }
      guard let value = try? JSONSerialization.jsonObject(with: body) else {
        return found + ["\(name): the body is not JSON"]
      }
      found += check(value, resolved(schema), at: "body").map { "\(name): \($0)" }
    } else if (operation["requestBody"] as? [String: Any])?["required"] as? Bool == true {
      found.append("\(name): the required body is missing")
    }
    return found
  }

  /// The operation of `method` whose path template matches `rawPath` segment by segment, an
  /// encoded `/` staying inside its segment and a parameter never empty; a template with fewer
  /// parameters wins, so a literal path is preferred over a parameter. With the parameters' values,
  /// decoded as the server reads them.
  private func operation(_ method: String, _ rawPath: String)
    -> (String, [String: Any], [String: String])?
  {
    let segments = rawPath.split(separator: "/", omittingEmptySubsequences: false)
    let templates = (document["paths"] as! [String: [String: Any]]).sorted {
      ($0.key.filter { $0 == "{" }.count, $0.key) < ($1.key.filter { $0 == "{" }.count, $1.key)
    }
    for (template, item) in templates {
      let parts = template.split(separator: "/", omittingEmptySubsequences: false)
      guard parts.count == segments.count,
        zip(parts, segments).allSatisfy({ $0.hasPrefix("{") ? !$1.isEmpty : $0 == $1 }),
        let operation = item[method.lowercased()] as? [String: Any]
      else { continue }
      var values: [String: String] = [:]
      for (part, segment) in zip(parts, segments) where part.hasPrefix("{") {
        values[String(part.dropFirst().dropLast())] =
          String(segment).removingPercentEncoding ?? String(segment)
      }
      return (template, operation, values)
    }
    return nil
  }

  private func resolved(_ node: Any) -> [String: Any] {
    var node = node as? [String: Any] ?? [:]
    while let ref = node["$ref"] as? String {
      var target: Any = document
      for key in ref.dropFirst(2).split(separator: "/") {
        target = (target as! [String: Any])[String(key)]!
      }
      node = target as! [String: Any]
    }
    return node
  }

  private func queryValue(_ text: String, _ schema: [String: Any]) -> Any {
    switch schema["type"] as? String {
    case "integer": Int(text).map { $0 as Any } ?? text
    case "boolean": text == "true" ? true : text == "false" ? false : text as Any
    default: text
    }
  }

  private func check(_ value: Any, _ schema: [String: Any], at path: String) -> [String] {
    if let options = schema["enum"] as? [Any],
      !options.contains(where: { "\($0)" == "\(value)" })
    {
      return ["\(path) is \(value), not one of the spec's values"]
    }
    switch schema["type"] as? String {
    case "object":
      guard let object = value as? [String: Any] else { return ["\(path) is not an object"] }
      return checkObject(object, schema, at: path)
    case "array":
      guard let array = value as? [Any] else { return ["\(path) is not an array"] }
      var found: [String] = []
      if let min = schema["minItems"] as? Int, array.count < min {
        found.append("\(path) has fewer than \(min) items")
      }
      if let max = schema["maxItems"] as? Int, array.count > max {
        found.append("\(path) has more than \(max) items")
      }
      let items = resolved(schema["items"] ?? [:])
      for (index, item) in array.enumerated() {
        found += check(item, items, at: "\(path)[\(index)]")
      }
      return found
    case "string":
      guard let string = value as? String else { return ["\(path) is not a string"] }
      return checkString(string, schema, at: path)
    case "boolean":
      return value is Bool || (value as? NSNumber).map(isBool) == true
        ? [] : ["\(path) is not a boolean"]
    case "integer":
      guard let number = value as? NSNumber, !isBool(number),
        number.doubleValue == number.doubleValue.rounded()
      else { return ["\(path) is not an integer"] }
      if let min = schema["minimum"] as? Double, number.doubleValue < min {
        return ["\(path) is below \(min)"]
      }
      if let max = schema["maximum"] as? Double, number.doubleValue > max {
        return ["\(path) is above \(max)"]
      }
      return []
    default:
      return value is NSNull ? ["\(path) is null"] : []
    }
  }

  private func checkObject(
    _ object: [String: Any], _ schema: [String: Any], at path: String
  ) -> [String] {
    var found: [String] = []
    let properties = schema["properties"] as? [String: Any] ?? [:]
    for key in schema["required"] as? [String] ?? [] where object[key] == nil {
      found.append("\(path).\(key) is required")
    }
    let names = resolved(schema["propertyNames"] ?? [:])
    for (key, value) in object.sorted(by: { $0.key < $1.key }) {
      found += checkString(key, names, at: "\(path) property name \(key)")
      if let property = properties[key] {
        found += check(value, resolved(property), at: "\(path).\(key)")
      } else if schema["additionalProperties"] as? Bool == false {
        found.append("\(path).\(key) is not in the schema")
      } else if let additional = schema["additionalProperties"] as? [String: Any] {
        found += check(value, resolved(additional), at: "\(path).\(key)")
      }
    }
    return found
  }

  private func checkString(_ string: String, _ schema: [String: Any], at path: String)
    -> [String]
  {
    var found: [String] = []
    if let min = schema["minLength"] as? Int, string.count < min {
      found.append("\(path) is shorter than \(min)")
    }
    if let max = schema["maxLength"] as? Int, string.count > max {
      found.append("\(path) is longer than \(max)")
    }
    if let pattern = schema["pattern"] as? String,
      string.range(of: pattern, options: .regularExpression) == nil
    {
      found.append("\(path) does not match \(pattern)")
    }
    if schema["format"] as? String == "date-time", Self.dateTime(string) == nil {
      found.append("\(path) is not a date-time")
    }
    return found
  }

  private func isBool(_ number: NSNumber) -> Bool {
    String(cString: number.objCType) == "c"
  }

  private static func dateTime(_ string: String) -> Date? {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    if let date = formatter.date(from: string) { return date }
    formatter.formatOptions = [.withInternetDateTime]
    return formatter.date(from: string)
  }
}
