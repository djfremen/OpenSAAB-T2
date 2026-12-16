// SPDX-License-Identifier: MPL-2.0
import AppKit
import AVFoundation
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation

/// Private in-app test video recorder for macOS.
/// - Renders ONLY OpenSAAB's own visible NSWindows (main window, sheets, pop-up alerts)
///   via AppKit view-backing capture — never requests macOS Screen Recording TCC access
///   and cannot capture other apps, the desktop, notifications, system UI, or keyboard.
/// - Automatically pauses whenever OpenSAAB loses foreground focus (!NSApp.isActive)
///   and resumes in the same MP4 when OpenSAAB returns to the front.
/// - Covers the emulated Tech 2 LCD area with "VIN hidden" while VinPrivacy.hidden and
///   the emulator screen text contains a VIN.
/// - Retains at most 5 clips in `<state>/screen-videos/` (5-minute cap per clip).
final class OpenSAABVideoRecorder {
  static let maxDurationSeconds: TimeInterval = 300
  static let maxClips = 5
  static let fps: Int32 = 6

  private let directory: URL
  private weak var shell: Shell?
  private var writer: AVAssetWriter?
  private var input: AVAssetWriterInput?
  private var adaptor: AVAssetWriterInputPixelBufferAdaptor?
  private var timer: Timer?
  private var activeFile: URL?
  private var startedWall: Date?
  private var startedMonotonic: TimeInterval = 0
  private var pausedAccumulated: TimeInterval = 0
  private var pauseBeganMonotonic: TimeInterval?
  private var videoWidth = 960
  private var videoHeight = 680
  private var frameCount: Int64 = 0
  private var lastPresentationNs: Int64 = -1
  private var stopping = false
  private var activeObserver: NSObjectProtocol?
  private var resignObserver: NSObjectProtocol?

  private(set) var isRecording = false
  private(set) var isPausedForBackground = false
  var onStateChanged: (() -> Void)?

  init(stateDirectory: URL, shell: Shell?) {
    self.directory = stateDirectory.appendingPathComponent("screen-videos", isDirectory: true)
    self.shell = shell
  }

  deinit {
    removeAppObservers()
  }

  func toggle(from window: NSWindow?) {
    if isRecording {
      stop(reason: "Stopped by operator")
    } else {
      confirmAndStart(window: window)
    }
  }

  private func confirmAndStart(window: NSWindow?) {
    let alert = NSAlert()
    alert.messageText = "Record private OpenSAAB test video?"
    alert.informativeText =
      "Records OpenSAAB’s own windows and pop-ups only (including Physical Tech 2, adapter prompts, and setup sheets). Pauses automatically while another app is in front and never records other apps, the desktop, or the keyboard.\n\nVINs stay hidden by default until you choose Show VIN. Clips stop automatically after 5 minutes and stay private in OpenSAAB’s app folder (max 5 clips kept)."
    alert.addButton(withTitle: "Start recording")
    alert.addButton(withTitle: "Cancel")
    guard alert.runModal() == .alertFirstButtonReturn else { return }
    do {
      try start()
    } catch {
      shell?.showError("Could not start test video recording: \(error.localizedDescription)")
    }
  }

  func start() throws {
    guard !isRecording else { return }
    try fm.createDirectory(at: directory, withIntermediateDirectories: true)
    pruneOldClips(keeping: Self.maxClips - 1)

    let win = primaryWindow()
    let winSize = win?.contentView?.bounds.size ?? NSSize(width: 960, height: 680)
    let scale = min(1.0, 960.0 / max(1.0, winSize.width))
    let w = max(320, (Int(winSize.width * scale) / 2) * 2)
    let footerH = 44
    let h = max(240, ((Int(winSize.height * scale) + footerH) / 2) * 2)
    videoWidth = w
    videoHeight = h

    let stamp = Int64(Date().timeIntervalSince1970 * 1000)
    let file = directory.appendingPathComponent("screen-\(stamp)-\(UUID().uuidString.lowercased()).mp4")
    if fm.fileExists(atPath: file.path) { try? fm.removeItem(at: file) }

    let writer = try AVAssetWriter(outputURL: file, fileType: .mp4)
    let settings: [String: Any] = [
      AVVideoCodecKey: AVVideoCodecType.h264,
      AVVideoWidthKey: w,
      AVVideoHeightKey: h,
      AVVideoCompressionPropertiesKey: [
        AVVideoAverageBitRateKey: 1_400_000,
        AVVideoMaxKeyFrameIntervalKey: Int(Self.fps * 2),
      ],
    ]
    let input = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
    input.expectsMediaDataInRealTime = true
    let attrs: [String: Any] = [
      kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA),
      kCVPixelBufferWidthKey as String: w,
      kCVPixelBufferHeightKey as String: h,
      kCVPixelBufferCGImageCompatibilityKey as String: true,
      kCVPixelBufferCGBitmapContextCompatibilityKey as String: true,
    ]
    let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: attrs)
    guard writer.canAdd(input) else { throw ShellError.message("Cannot configure H.264 video writer") }
    writer.add(input)
    guard writer.startWriting() else {
      throw writer.error ?? ShellError.message("Could not start video writer")
    }
    writer.startSession(atSourceTime: .zero)

    self.writer = writer
    self.input = input
    self.adaptor = adaptor
    self.activeFile = file
    self.startedWall = Date()
    self.startedMonotonic = ProcessInfo.processInfo.systemUptime
    self.pausedAccumulated = 0
    self.pauseBeganMonotonic = nil
    self.frameCount = 0
    self.lastPresentationNs = -1
    self.stopping = false
    self.isRecording = true
    self.isPausedForBackground = false

    installAppObservers()
    let t = Timer(timeInterval: 1.0 / Double(Self.fps), repeats: true) { [weak self] _ in
      self?.captureTick()
    }
    RunLoop.main.add(t, forMode: .common) // keeps capturing during modal alerts/sheets!
    self.timer = t
    captureTick()
    onStateChanged?()
  }

  func stop(reason: String = "Stopped", completion: ((URL?) -> Void)? = nil) {
    guard isRecording, !stopping else { completion?(nil); return }
    stopping = true
    timer?.invalidate()
    timer = nil
    removeAppObservers()

    let finishedFile = activeFile
    let w = writer
    let i = input
    self.writer = nil
    self.input = nil
    self.adaptor = nil
    self.activeFile = nil
    self.isRecording = false
    self.isPausedForBackground = false
    self.stopping = false
    onStateChanged?()

    guard let w, let i else { completion?(nil); return }
    i.markAsFinished()
    w.finishWriting { [weak self] in
      DispatchQueue.main.async {
        self?.pruneOldClips(keeping: Self.maxClips)
        let saved = (w.status == .completed) ? finishedFile : nil
        completion?(saved)
      }
    }
  }

  func listClips() -> [URL] {
    guard let items = try? fm.contentsOfDirectory(
      at: directory,
      includingPropertiesForKeys: [.contentModificationDateKey, .fileSizeKey],
      options: [.skipsHiddenFiles]
    ) else { return [] }
    return items
      .filter { $0.pathExtension.lowercased() == "mp4" }
      .sorted { $0.lastPathComponent > $1.lastPathComponent }
  }

  func revealFolder() {
    try? fm.createDirectory(at: directory, withIntermediateDirectories: true)
    NSWorkspace.shared.activateFileViewerSelecting([directory])
  }

  func deleteAllClips() {
    for clip in listClips() { try? fm.removeItem(at: clip) }
  }

  var elapsedFormatted: String {
    guard isRecording else { return "00:00" }
    let sec = Int(max(0, activeElapsedSeconds()))
    return String(format: "%02d:%02d", sec / 60, sec % 60)
  }

  private func activeElapsedSeconds() -> TimeInterval {
    let now = ProcessInfo.processInfo.systemUptime
    let currentPause = pauseBeganMonotonic.map { max(0, now - $0) } ?? 0
    return max(0, now - startedMonotonic - pausedAccumulated - currentPause)
  }

  private func installAppObservers() {
    removeAppObservers()
    resignObserver = NotificationCenter.default.addObserver(
      forName: NSApplication.didResignActiveNotification, object: nil, queue: .main
    ) { [weak self] _ in
      guard let self, self.isRecording, !self.isPausedForBackground else { return }
      self.isPausedForBackground = true
      self.pauseBeganMonotonic = ProcessInfo.processInfo.systemUptime
      self.onStateChanged?()
    }
    activeObserver = NotificationCenter.default.addObserver(
      forName: NSApplication.didBecomeActiveNotification, object: nil, queue: .main
    ) { [weak self] _ in
      guard let self, self.isRecording, self.isPausedForBackground else { return }
      if let began = self.pauseBeganMonotonic {
        self.pausedAccumulated += max(0, ProcessInfo.processInfo.systemUptime - began)
      }
      self.pauseBeganMonotonic = nil
      self.isPausedForBackground = false
      self.onStateChanged?()
    }
  }

  private func removeAppObservers() {
    if let o = activeObserver { NotificationCenter.default.removeObserver(o) }
    if let o = resignObserver { NotificationCenter.default.removeObserver(o) }
    activeObserver = nil
    resignObserver = nil
  }

  private func primaryWindow() -> NSWindow? {
    if let w = shell?.window { return w }
    return NSApp.windows.first { $0.isVisible && !$0.isMiniaturized }
  }

  private func captureTick() {
    guard isRecording, !stopping, let input, let adaptor else { return }
    // Pause automatically while another app is in front (never record other apps).
    if !NSApp.isActive && shell?.checkingLayout != true {
      if !isPausedForBackground {
        isPausedForBackground = true
        pauseBeganMonotonic = ProcessInfo.processInfo.systemUptime
        onStateChanged?()
      }
      return
    }
    let elapsed = activeElapsedSeconds()
    if elapsed >= Self.maxDurationSeconds {
      stop(reason: "5-minute limit reached")
      return
    }
    guard input.isReadyForMoreMediaData else { return }
    guard let pool = adaptor.pixelBufferPool else { return }

    var pxBuffer: CVPixelBuffer?
    guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pxBuffer) == kCVReturnSuccess,
          let buffer = pxBuffer else { return }

    CVPixelBufferLockBaseAddress(buffer, [])
    defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
    guard let base = CVPixelBufferGetBaseAddress(buffer) else { return }
    let bytesPerRow = CVPixelBufferGetBytesPerRow(buffer)
    let colorSpace = CGColorSpaceCreateDeviceRGB()
    let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
    guard let ctx = CGContext(
      data: base,
      width: videoWidth,
      height: videoHeight,
      bitsPerComponent: 8,
      bytesPerRow: bytesPerRow,
      space: colorSpace,
      bitmapInfo: bitmapInfo
    ) else { return }

    // Background fill
    ctx.setFillColor(CGColor(red: 0.05, green: 0.09, blue: 0.13, alpha: 1.0))
    ctx.fill(CGRect(x: 0, y: 0, width: videoWidth, height: videoHeight))

    let footerHeight: CGFloat = 44
    let contentArea = CGRect(x: 0, y: footerHeight, width: CGFloat(videoWidth), height: CGFloat(videoHeight) - footerHeight)

    // Render OpenSAAB's own primary window + any visible OpenSAAB sheets/pop-up dialogs
    if let mainWin = primaryWindow(), let mainView = mainWin.contentView {
      drawAppView(mainView, into: ctx, targetRect: contentArea)
      // Cover emulator LCD with "VIN hidden" while VIN privacy is active and guest screen shows a VIN.
      if VinPrivacy.hidden, let sh = shell, !sh.lcd.isHiddenOrHasHiddenAncestor, sh.lcdShowsVinNow() {
        let lcdRectInView = sh.lcd.convert(sh.lcd.bounds, to: mainView)
        let sx = contentArea.width / max(1, mainView.bounds.width)
        let sy = contentArea.height / max(1, mainView.bounds.height)
        let cover = CGRect(
          x: contentArea.minX + lcdRectInView.minX * sx,
          y: contentArea.minY + lcdRectInView.minY * sy,
          width: lcdRectInView.width * sx,
          height: lcdRectInView.height * sy
        )
        ctx.setFillColor(CGColor(red: 0.04, green: 0.08, blue: 0.12, alpha: 1.0))
        ctx.fill(cover)
        drawCenteredText("VIN hidden", in: cover, ctx: ctx, size: 18, color: NSColor(calibratedRed: 0.56, green: 0.85, blue: 0.82, alpha: 1.0))
      }

      // Overlay any OpenSAAB-owned pop-up windows, sheets, or alerts (excluding system windows)
      let overlays = NSApp.orderedWindows.reversed().filter { win in
        win !== mainWin && win.isVisible && !win.isMiniaturized && win.contentView != nil
          && win.frame.width >= 120 && win.frame.height >= 60
      }
      if !overlays.isEmpty {
        ctx.setFillColor(CGColor(red: 0, green: 0, blue: 0, alpha: 0.45))
        ctx.fill(contentArea)
        let sx = contentArea.width / max(1, mainWin.frame.width)
        let sy = contentArea.height / max(1, mainWin.frame.height)
        for overlay in overlays {
          guard let ovView = overlay.contentView else { continue }
          let ow = min(contentArea.width - 24, max(220, ovView.bounds.width * sx))
          let oh = min(contentArea.height - 24, max(120, ovView.bounds.height * sy))
          let ox = contentArea.midX - ow / 2
          let oy = contentArea.midY - oh / 2
          drawAppView(ovView, into: ctx, targetRect: CGRect(x: ox, y: oy, width: ow, height: oh))
        }
      }
    }

    // Draw UTC timecode + version footer bar (matches Android Tech2Video.java footer)
    let footerRect = CGRect(x: 0, y: 0, width: CGFloat(videoWidth), height: footerHeight)
    ctx.setFillColor(CGColor(red: 0.03, green: 0.06, blue: 0.09, alpha: 1.0))
    ctx.fill(footerRect)
    drawFooter(in: footerRect, elapsed: elapsed, ctx: ctx)

    var ptsNs = Int64(elapsed * 1_000_000_000.0)
    if ptsNs <= lastPresentationNs { ptsNs = lastPresentationNs + (1_000_000_000 / Int64(Self.fps)) }
    lastPresentationNs = ptsNs
    let pts = CMTime(value: ptsNs, timescale: 1_000_000_000)
    if adaptor.append(buffer, withPresentationTime: pts) {
      frameCount += 1
    }
  }

  private func drawAppView(_ view: NSView, into ctx: CGContext, targetRect: CGRect) {
    let bounds = view.bounds
    guard bounds.width > 1, bounds.height > 1,
          let rep = view.bitmapImageRepForCachingDisplay(in: bounds) else { return }
    view.cacheDisplay(in: bounds, to: rep)
    guard let cg = rep.cgImage else { return }
    ctx.interpolationQuality = .high
    ctx.draw(cg, in: targetRect)
  }

  private func drawFooter(in rect: CGRect, elapsed: TimeInterval, ctx: CGContext) {
    let utcFmt = DateFormatter()
    utcFmt.locale = Locale(identifier: "en_US_POSIX")
    utcFmt.timeZone = TimeZone(secondsFromGMT: 0)
    utcFmt.dateFormat = "yyyy-MM-dd HH:mm:ss.SSS 'UTC'"
    let utcStr = utcFmt.string(from: Date())
    let mins = Int(elapsed) / 60
    let secs = elapsed - Double(mins * 60)
    let relStr = String(format: "+%02d:%06.3f", mins, secs)
    let privacyTag = VinPrivacy.hidden ? "VIN hidden" : "VIN shown"

    NSGraphicsContext.saveGraphicsState()
    let nsCtx = NSGraphicsContext(cgContext: ctx, flipped: false)
    NSGraphicsContext.current = nsCtx
    let redDot = NSBezierPath(ovalIn: NSRect(x: 14, y: rect.midY - 4, width: 8, height: 8))
    NSColor.systemRed.setFill()
    redDot.fill()

    let leftAttr: [NSAttributedString.Key: Any] = [
      .font: NSFont.monospacedSystemFont(ofSize: 12, weight: .semibold),
      .foregroundColor: NSColor(calibratedRed: 0.85, green: 0.94, blue: 0.97, alpha: 1),
    ]
    let subAttr: [NSAttributedString.Key: Any] = [
      .font: NSFont.monospacedSystemFont(ofSize: 10.5, weight: .regular),
      .foregroundColor: NSColor(calibratedRed: 0.56, green: 0.72, blue: 0.80, alpha: 1),
    ]
    let rightAttr: [NSAttributedString.Key: Any] = [
      .font: NSFont.monospacedSystemFont(ofSize: 12, weight: .bold),
      .foregroundColor: NSColor(calibratedRed: 0.56, green: 0.85, blue: 0.82, alpha: 1),
    ]
    (utcStr as NSString).draw(at: NSPoint(x: 28, y: 22), withAttributes: leftAttr)
    ("OpenSAAB \(shellVersion) · \(privacyTag)" as NSString).draw(at: NSPoint(x: 28, y: 6), withAttributes: subAttr)
    let relSize = (relStr as NSString).size(withAttributes: rightAttr)
    (relStr as NSString).draw(at: NSPoint(x: rect.maxX - relSize.width - 14, y: 22), withAttributes: rightAttr)
    NSGraphicsContext.restoreGraphicsState()
  }

  private func drawCenteredText(_ text: String, in rect: CGRect, ctx: CGContext, size: CGFloat, color: NSColor) {
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: false)
    let attrs: [NSAttributedString.Key: Any] = [
      .font: NSFont.systemFont(ofSize: size, weight: .semibold),
      .foregroundColor: color,
    ]
    let sz = (text as NSString).size(withAttributes: attrs)
    (text as NSString).draw(at: NSPoint(x: rect.midX - sz.width / 2, y: rect.midY - sz.height / 2), withAttributes: attrs)
    NSGraphicsContext.restoreGraphicsState()
  }

  private func pruneOldClips(keeping limit: Int) {
    let clips = listClips()
    guard clips.count > limit else { return }
    for old in clips.dropFirst(max(0, limit)) {
      try? fm.removeItem(at: old)
    }
  }

  static func selfCheck(tempDir: URL, shell: Shell) throws -> Bool {
    guard VinPrivacy.selfCheck() else { return false }
    let rec = OpenSAABVideoRecorder(stateDirectory: tempDir, shell: shell)
    try rec.start()
    guard rec.isRecording else { return false }
    let captureUntil = Date().addingTimeInterval(0.4)
    while Date() < captureUntil {
      RunLoop.current.run(until: Date().addingTimeInterval(0.05))
    }
    var done = false
    var produced: URL?
    rec.stop(reason: "self-check") { url in
      produced = url
      done = true
    }
    let finishLimit = Date().addingTimeInterval(5)
    while !done && Date() < finishLimit {
      RunLoop.current.run(until: Date().addingTimeInterval(0.05))
    }
    guard done, let mp4 = produced, fm.fileExists(atPath: mp4.path) else { return false }
    let size = (try? fm.attributesOfItem(atPath: mp4.path)[.size] as? NSNumber)?.intValue ?? 0
    return size > 256
  }
}
