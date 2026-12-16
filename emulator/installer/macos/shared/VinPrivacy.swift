// SPDX-License-Identifier: MPL-2.0
import Foundation

/// VINs are hidden in the app UI and in private test videos until the operator
/// explicitly chooses "Show VIN". Every app launch starts hidden.
/// Stored files, API requests, and local backups remain unchanged.
enum VinPrivacy {
  private static let regex = try! NSRegularExpression(
    pattern: "(?<![A-Za-z0-9])(?=[A-HJ-NPR-Z0-9]*[0-9])[A-HJ-NPR-Z0-9]{17}(?![A-Za-z0-9])"
  )
  private static let dots = "••••••••••••••"
  private static var _shown = false
  private static var observers: [UUID: () -> Void] = [:]

  static var shown: Bool { _shown }
  static var hidden: Bool { !_shown }

  static func contains(_ text: String?) -> Bool {
    guard let text, !text.isEmpty else { return false }
    let range = NSRange(text.startIndex..<text.endIndex, in: text)
    return regex.firstMatch(in: text, options: [], range: range) != nil
  }

  /// Keep the 3-character WMI prefix and mask the remaining 14 characters while hidden.
  static func mask(_ text: String) -> String {
    guard !_shown, !text.isEmpty else { return text }
    let ns = text as NSString
    let matches = regex.matches(in: text, options: [], range: NSRange(location: 0, length: ns.length))
    guard !matches.isEmpty else { return text }
    let mutable = NSMutableString(string: text)
    for match in matches.reversed() {
      let token = ns.substring(with: match.range)
      let prefix = String(token.prefix(3))
      mutable.replaceCharacters(in: match.range, with: prefix + dots)
    }
    return mutable as String
  }

  static func setShown(_ value: Bool) {
    guard _shown != value else { return }
    _shown = value
    for notify in observers.values { notify() }
  }

  static func toggle() {
    setShown(!_shown)
  }

  static var toggleMenuTitle: String {
    _shown ? "Hide VIN (currently shown in app and videos)" : "Show VIN"
  }

  @discardableResult
  static func observe(_ callback: @escaping () -> Void) -> UUID {
    let id = UUID()
    observers[id] = callback
    return id
  }

  static func removeObserver(_ id: UUID) {
    observers.removeValue(forKey: id)
  }

  static func selfCheck() -> Bool {
    let previous = _shown
    defer { _shown = previous }
    _shown = false
    let sample = "VIN YS3FD49YX41012017 ready"
    guard contains(sample), mask(sample) == "VIN YS3•••••••••••••• ready" else { return false }
    guard !contains("ABCDEFGHIJKLMNOPR") else { return false } // no digit -> not a VIN
    _shown = true
    guard mask(sample) == sample else { return false }
    return true
  }
}
