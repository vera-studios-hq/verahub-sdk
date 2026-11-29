import Foundation

/// Time the system grants a backgrounded app to finish work before it suspends the app, so tests
/// can stand in for the system.
package protocol BackgroundTime: Sendable {
  /// Asks for background time. The system calls `expired` when the time runs out first; the
  /// returned closure gives the time back, and must be called once either way.
  func begin(expired: @escaping @Sendable () -> Void) -> @Sendable () -> Void
}

#if os(iOS) || os(tvOS) || os(visionOS)
  /// Foundation's expiring activity, which apps and app extensions can use without UIKit. The
  /// activity lasts while the system's block runs, so that block waits until the time is given
  /// back.
  struct SystemBackgroundTime: BackgroundTime {
    func begin(expired: @escaping @Sendable () -> Void) -> @Sendable () -> Void {
      let given = DispatchSemaphore(value: 0)
      ProcessInfo.processInfo.performExpiringActivity(
        withReason: "Sending VeraHub offer views"
      ) { hasExpired in
        if hasExpired {
          expired()
        } else {
          given.wait()
        }
      }
      return { given.signal() }
    }
  }
#endif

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
      onExpiry()
      Self.end(state)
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

  private static func end(_ state: Locked<State>) {
    let giveBack = state.withLock { current -> (@Sendable () -> Void)? in
      defer { current = .over }
      if case .held(let giveBack) = current { return giveBack }
      return nil
    }
    giveBack?()
  }
}
