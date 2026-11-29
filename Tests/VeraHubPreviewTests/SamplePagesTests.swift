import Foundation
import Testing

@testable import VeraHubPreview

/// The preview's paging, on lists longer than the sample's, against the API's rules: up to
/// `limit` items (50 without one), continued after the cursor's last item.
@Suite struct SamplePagesTests {
  private let items: [[String: Any]] = (1...51).map { ["id": "i-\($0)"] }
  private let id: ([String: Any]) -> String? = { $0["id"] as? String }

  private func ids(_ page: [[String: Any]]) -> [String] { page.compactMap(id) }

  private func query(limit: Int? = nil, cursor: String? = nil) -> [URLQueryItem] {
    [
      limit.map { URLQueryItem(name: "limit", value: String($0)) },
      cursor.map { URLQueryItem(name: "cursor", value: $0) },
    ].compactMap { $0 }
  }

  @Test func withoutALimitAPageHolds50() throws {
    let first = try #require(SamplePages.page(items, list: "l", id: id, query: query()))
    #expect(first.items.count == 50)
    #expect(first.next == "l:i-50")

    let second = try #require(
      SamplePages.page(items, list: "l", id: id, query: query(cursor: first.next)))
    #expect(ids(second.items) == ["i-51"])
    #expect(second.next == nil)
  }

  @Test func aChosenLimitIsKeptAndAnItemAddedAtTheTopRepeatsNone() throws {
    let first = try #require(SamplePages.page(items, list: "l", id: id, query: query(limit: 2)))
    #expect(ids(first.items) == ["i-1", "i-2"])

    let grown = [["id": "new"]] + items
    let second = try #require(
      SamplePages.page(grown, list: "l", id: id, query: query(limit: 2, cursor: first.next)))
    #expect(ids(second.items) == ["i-3", "i-4"])
  }

  @Test(arguments: [(0, 1), (-1, 1), (101, 100), (500, 100)])
  func aLimitOutsideTheAPIsRangeIsKeptInIt(limit: Int, count: Int) throws {
    let long: [[String: Any]] = (1...150).map { ["id": "i-\($0)"] }
    let page = try #require(SamplePages.page(long, list: "l", id: id, query: query(limit: limit)))
    #expect(page.items.count == count)
  }

  @Test func theListOfACursorIsWhatItContinues() {
    #expect(SamplePages.list(of: query()) == nil)
    #expect(SamplePages.list(of: query(cursor: "feed-1:i-3")) == "feed-1")
  }

  @Test(arguments: ["other:i-3", "l:gone", "garbage"])
  func aCursorOfAnotherListOrOfNoItemIsRefused(cursor: String) {
    #expect(SamplePages.page(items, list: "l", id: id, query: query(cursor: cursor)) == nil)
  }
}
