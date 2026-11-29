import Foundation

/// Time the system grants a backgrounded app to finish work before it suspends the app, so tests
/// can stand in for the system.
package protocol BackgroundTime: Sendable {
  /// Asks for background time. The system calls `expired` when the time runs out first; the
  /// returned closure gives the time back, and must be called once either way.
  func begin(expired: @escaping @Sendable () -> Void) -> @Sendable () -> Void
}

/// Foundation's expiring activity, which apps and app extensions can use without UIKit. The
/// activity lasts while the system's block runs, so that block waits until the time is given
/// back. The system calls the block again with `true` when the time runs out, or only with
/// `true` when it grants none.
struct SystemBackgroundTime: BackgroundTime {
  /// `ProcessInfo.performExpiringActivity(withReason:using:)`, or a stand-in for tests.
  typealias Perform = @Sendable (String, @escaping @Sendable (Bool) -> Void) -> Void

  private let perform: Perform

  init(perform: @escaping Perform) { self.perform = perform }

  #if os(iOS) || os(tvOS) || os(visionOS)
    init() {
      self.init { reason, block in
        ProcessInfo.processInfo.performExpiringActivity(withReason: reason, using: block)
      }
    }
  #endif

  func begin(expired: @escaping @Sendable () -> Void) -> @Sendable () -> Void {
    let given = DispatchSemaphore(value: 0)
    perform("Sending VeraHub offer views") { hasExpired in
      if hasExpired {
        expired()
      } else {
        given.wait()
      }
    }
    return { given.signal() }
  }
}

/// One claim of background time, given back exactly once: when the work is done or when the
/// time ran out, whichever comes first.
final class BackgroundClaim: Sendable {
  private enum State {
    case asking
    case held(@Sendable () -> Void)
    case over
  }

  private let state: Locked<State>

  init(_ time: any BackgroundTime, onExpiry: @escaping @Sendable () -> Void) {
    let state = Locked(State.asking)
    self.state = state
    let giveBack = time.begin {
      // A claim given back already has nothing left to cut off.
      if Self.end(state) { onExpiry() }
    }
    // The time may have run out already, while `begin` was asking for it.
    let endedEarly = state.withLock { current -> Bool in
      if case .over = current { return true }
      current = .held(giveBack)
      return false
    }
    if endedEarly { giveBack() }
  }

  /// Gives the time back, unless it was given back already.
  func end() { Self.end(state) }

  /// Ends the claim; `false` if it was over already.
  @discardableResult
  private static func end(_ state: Locked<State>) -> Bool {
    let (wasOver, giveBack) = state.withLock { current -> (Bool, (@Sendable () -> Void)?) in
      defer { current = .over }
      switch current {
      case .asking: return (false, nil)
      case .held(let giveBack): return (false, giveBack)
      case .over: return (true, nil)
      }
    }
    giveBack?()
    return !wasOver
  }
}
