// SPDX-License-Identifier: MPL-2.0
import Darwin
import Foundation

/// Offline presentation fixture, isolated from physical workers, card status and saved results.
/// Source bytes are consumed as data only. Leaving the mode discards the private image.
final class SlimSimulation {
  static let size = 714
  private static func initial() -> Data {
    Data((0..<size).map { UInt8(truncatingIfNeeded: 37 * $0 + 13) })
  }

  enum InputError: Error { case unavailable, wrongSize }
  // A stale picker callback must still discard its private buffer.
  final class Candidate {
    fileprivate var bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    deinit { bytes.resetBytes(in: 0..<bytes.count) }
  }

  /// Bound both the file type and actual bytes read. A file can change after the panel closes.
  static func load(_ url: URL) throws -> Candidate {
    guard url.isFileURL, let values = try? url.resourceValues(forKeys: [
      .volumeIsLocalKey, .isRegularFileKey, .isUbiquitousItemKey
    ]), values.volumeIsLocal == true, values.isRegularFile == true,
      values.isUbiquitousItem != true else { throw InputError.unavailable }
    let fd = Darwin.open(url.path, O_RDONLY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW)
    guard fd >= 0 else { throw InputError.unavailable }
    defer { Darwin.close(fd) }
    var info = stat()
    guard fstat(fd, &info) == 0, info.st_mode & S_IFMT == S_IFREG else { throw InputError.unavailable }
    guard info.st_size == size else { throw InputError.wrongSize }
    let candidate = Candidate(Data(count: size + 1))
    let used = try candidate.bytes.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) -> Int in
      guard let start = buffer.baseAddress else { throw InputError.unavailable }
      var count = 0
      while count < buffer.count {
        let read = Darwin.read(fd, start.advanced(by: count), buffer.count - count)
        if read < 0 && errno == EINTR { continue }
        if read < 0 { throw InputError.unavailable }
        if read == 0 { break }
        count += read
      }
      return count
    }
    guard used == size else { throw InputError.wrongSize }
    candidate.bytes.removeLast()
    return candidate
  }

  enum Step: Equatable { case idle, reading(Int), exit, complete, failed }
  private var image = initial()
  private var snapshot = Data()
  private var received = Data()
  private var exiting = false
  private(set) var injected = false
  var running: Bool { !snapshot.isEmpty }

  deinit {
    stop()
    image.resetBytes(in: 0..<image.count)
  }

  func inject(_ candidate: Candidate) -> Bool {
    guard !running, candidate.bytes.count == Self.size else { return false }
    image.resetBytes(in: 0..<image.count)
    swap(&image, &candidate.bytes)
    candidate.bytes.removeAll()
    injected = true
    return true
  }

  func reset() {
    stop()
    image.resetBytes(in: 0..<image.count)
    image = Self.initial()
    injected = false
  }

  func start() -> Bool {
    guard !running, image.count == Self.size else { return false }
    snapshot = image.withUnsafeBytes { Data($0) }
    return true
  }

  func stop() {
    snapshot.resetBytes(in: 0..<snapshot.count)
    snapshot.removeAll()
    received.resetBytes(in: 0..<received.count)
    received.removeAll()
    exiting = false
  }

  /// One bounded read per UI tick. Completion needs all bytes in order and a separate cleanup tick.
  func advance() -> Step {
    guard running else { return .idle }
    if received.count < snapshot.count {
      let end = min(received.count + 40, snapshot.count)
      received.append(snapshot[received.count..<end])
      return .reading(end)
    }
    guard received == image else { stop(); return .failed }
    if !exiting { exiting = true; return .exit }
    stop()
    return .complete
  }

  static func selfCheck() -> Bool {
    let model = SlimSimulation()
    let initial = Data((0..<size).map { UInt8((13 + $0 * 37) % 256) })
    let custom = Data((0..<size).map { UInt8(truncatingIfNeeded: 51 + $0 * 7 + $0 / 256) })
    guard model.image == initial, model.inject(Candidate(custom)), model.injected else { return false }
    for size in [0, 713, 715, 1428] {
      guard !model.inject(Candidate(Data(count: size))), model.image == custom else { return false }
    }
    guard model.start(), !model.start(), !model.inject(Candidate(initial)),
          model.advance() == .reading(40) else { return false }
    model.stop()
    guard model.advance() == .idle, model.received.isEmpty, !model.running else { return false }
    for expected in [custom, initial] {
      guard model.start() else { return false }
      for lower in stride(from: 0, to: size, by: 40) {
        let end = min(lower + 40, size)
        guard model.advance() == .reading(end), model.received == expected.prefix(end) else { return false }
      }
      guard model.advance() == .exit, model.advance() == .complete, !model.running,
            model.received.isEmpty, model.advance() == .idle else { return false }
      model.reset()
      guard !model.injected, model.image == initial else { return false }
    }
    return true
  }
}

/// Accept only compile-time messages and checked byte counts. No worker output, file paths or IDs.
struct SlimCompanionLog {
  enum Level: String { case info = "INFO", debug = "DEBUG", warn = "WARN", error = "ERROR" }
  enum Source: String { case panel = "Panel", read = "Read", port = "Link", sim = "Sim",
                        file = "File", cleanup = "Cleanup", service = "Service" }
  private static let utc: DateFormatter = {
    let format = DateFormatter()
    format.locale = Locale(identifier: "en_US_POSIX")
    format.timeZone = TimeZone(secondsFromGMT: 0)
    format.dateFormat = "HH:mm:ss.SSS"
    return format
  }()
  private var entries: [String] = []
  private var began = DispatchTime.now()
  private(set) var paused = false
  var text: String { entries.joined(separator: "\n") }
  var tail: String { entries.suffix(6).joined(separator: "\n") }

  mutating func pause() { paused.toggle() }
  mutating func clear() { entries.removeAll() }

  mutating func add(_ message: StaticString, _ source: Source = .panel,
                    _ level: Level = .info, validated: Int? = nil) {
    let now = DispatchTime.now()
    if entries.isEmpty { began = now }
    let elapsed = (now.uptimeNanoseconds - began.uptimeNanoseconds) / 1_000_000
    let stamp = Self.utc.string(from: Date())
    var line = "\(stamp) +\(elapsed)ms \(level.rawValue) [\(source.rawValue)] \(message)"
    if let n = validated, (0...SlimSimulation.size).contains(n) { line += " \(n)/714 bytes" }
    if entries.count == 240 { entries.removeFirst() }
    entries.append(line)
  }

  /// Structured operational telemetry (chunk progress, adapter, timing, status, sanitized reason, digest prefix).
  /// Callers must never pass raw card bytes, private keys, or full VIN strings here.
  mutating func addOperational(_ message: String, _ source: Source = .panel, _ level: Level = .info) {
    let clean = message.replacingOccurrences(of: "\n", with: " ").replacingOccurrences(of: "\r", with: " ")
    let now = DispatchTime.now()
    if entries.isEmpty { began = now }
    let elapsed = (now.uptimeNanoseconds - began.uptimeNanoseconds) / 1_000_000
    let stamp = Self.utc.string(from: Date())
    let line = "\(stamp) +\(elapsed)ms \(level.rawValue) [\(source.rawValue)] \(clean)"
    if entries.count == 240 { entries.removeFirst() }
    entries.append(line)
  }

  static func selfCheck() -> Bool {
    var log = Self()
    log.add("Ready")
    log.pause()
    for n in 1...250 { log.add("Read", .sim, .debug, validated: n) }
    guard log.paused, log.entries.count == 240, log.tail.split(separator: "\n").count == 6,
          log.entries.first?.hasSuffix("Read 11/714 bytes") == true else { return false }
    log.pause()
    log.add("Stop", .cleanup, .warn, validated: Int.max)
    guard log.text.hasSuffix("WARN [Cleanup] Stop") else { return false }
    log.clear()
    return !log.paused && log.text.isEmpty
  }
}
