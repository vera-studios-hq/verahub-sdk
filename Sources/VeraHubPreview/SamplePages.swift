import Foundation

/// The API's paging on a sample list: up to `limit` items (1 to 100, 50 without one) after the
/// cursor's last item. The cursor is `<list>:<id of the page's last item>`, so an item added at
/// the top between two pages repeats none, as with the API's keyset cursors.
enum SamplePages {
  typealias Object = [String: Any]

  /// The list a cursor continues; `nil` for a first page.
  static func list(of query: [URLQueryItem]) -> String? {
    cursor(query).map(\.list)
  }

  /// The page of `items` the query asks for in `list`, and the next page's cursor if there is
  /// one; `nil` when the cursor is not one of `list` or names no item of it.
  static func page(
    _ items: [Object], list: String, id: (Object) -> String?, query: [URLQueryItem]
  ) -> (items: [Object], next: String?)? {
    var start = 0
    if query.contains(where: { $0.name == "cursor" }) {
      guard let cursor = cursor(query), cursor.list == list,
        let index = items.firstIndex(where: { id($0) == cursor.after })
      else { return nil }
      start = index + 1
    }
    let asked = query.first { $0.name == "limit" }?.value.flatMap(Int.init) ?? 50
    let end = start + min(max(asked, 1), 100, items.count - start)
    let page = Array(items[start..<end])
    let next = end < items.count ? page.last.flatMap(id).map { "\(list):\($0)" } : nil
    return (page, next)
  }

  private static func cursor(_ query: [URLQueryItem]) -> (list: String, after: String)? {
    guard let cursor = query.first(where: { $0.name == "cursor" })?.value,
      let colon = cursor.lastIndex(of: ":")
    else { return nil }
    return (String(cursor[..<colon]), String(cursor[cursor.index(after: colon)...]))
  }
}
