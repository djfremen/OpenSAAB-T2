// SPDX-License-Identifier: MPL-2.0
import AppKit
import Foundation
import IOKit
import IOKit.serial
import IOKit.usb
import IOUSBHost

/// Thin macOS host binding for the Physical Tech 2 companion.
/// All Tech 2 wire framing, Keyspan USA-90 encoding/decoding, SSA validation, and
/// verified write-back live in the packaged Rust `opensaab-tech2-companion` worker binary.

enum Tech2AdapterKind: Equatable {
  case keyspanUsa19hs
  case posixSerial(path: String)
}

struct Tech2AdapterItem: Equatable {
  let kind: Tech2AdapterKind
  let label: String
  let detail: String
  let recommended: Bool
  let warning: String?
}

struct Tech2SsaSnapshot {
  let status: String
  let statusLabel: String
  let reason: String
  let vin: String?
  let immoCode: String?
  let infoCode: String?
  let seedRecords: Int
  let filledKeys: Int
  let readyForProcessing: Bool
  let sourceKind: String
  let sha256: String
  let ssaBase64: String
  let elapsedMs: Int?
  let cleanupConfirmed: Bool?
  let writeVerified: Bool

  static func parse(_ dict: [String: Any]) -> Tech2SsaSnapshot? {
    guard let status = dict["status"] as? String,
      let statusLabel = dict["status_label"] as? String,
      let sha256 = dict["sha256"] as? String,
      let ssaBase64 = dict["ssa_base64"] as? String
    else { return nil }
    let normalizedLabel = status == "INIT_AUTH" ? "[INIT-AUTH]" : statusLabel
    return Tech2SsaSnapshot(
      status: status,
      statusLabel: normalizedLabel,
      reason: dict["reason"] as? String ?? "",
      vin: dict["vin"] as? String,
      immoCode: dict["immo_code"] as? String,
      infoCode: dict["info_code"] as? String,
      seedRecords: dict["seed_records"] as? Int ?? 0,
      filledKeys: dict["filled_keys"] as? Int ?? 0,
      readyForProcessing: dict["ready_for_processing"] as? Bool ?? false,
      sourceKind: dict["source_kind"] as? String ?? "unknown",
      sha256: sha256,
      ssaBase64: ssaBase64,
      elapsedMs: dict["elapsed_ms"] as? Int,
      cleanupConfirmed: dict["cleanup_confirmed"] as? Bool,
      writeVerified: dict["write_verified"] as? Bool ?? false
    )
  }
}

enum Tech2AdapterDiscovery {
  static func discover() -> [Tech2AdapterItem] {
    var items: [Tech2AdapterItem] = []

    if hasKeyspanUsa19hs() {
      items.append(Tech2AdapterItem(
        kind: .keyspanUsa19hs,
        label: "Keyspan USA-19HS · Driverless USB",
        detail: "Verified Apple IOUSBHost bulk transport (06CD:0121 · 19200 8N1)",
        recommended: true,
        warning: nil
      ))
    }

    let devEntries = (try? fm.contentsOfDirectory(atPath: "/dev")) ?? []
    let serialPaths = devEntries
      .filter { $0.hasPrefix("cu.usbserial-") || $0.hasPrefix("cu.usbmodem") }
      .sorted()
      .map { "/dev/" + $0 }

    for path in serialPaths {
      let name = URL(fileURLWithPath: path).lastPathComponent
      let isCloneFtdi = name == "cu.usbserial-00000000"
      let isCh340Like = name.hasPrefix("cu.usbserial-1") && name.count <= 19
      if isCloneFtdi {
        items.append(Tech2AdapterItem(
          kind: .posixSerial(path: path),
          label: "USB Serial (\(name)) · Clone FTDI",
          detail: "Serial 00000000 · Known macOS AppleUSBFTDI RX issue",
          recommended: false,
          warning: "FTDI clone (00000000) typically returns 0 RX bytes on macOS."
        ))
      } else if isCh340Like {
        items.append(Tech2AdapterItem(
          kind: .posixSerial(path: path),
          label: "USB Serial (\(name)) · CH340",
          detail: "POSIX serial 19200 8N1 · May not pass Tech 2 RX on macOS",
          recommended: false,
          warning: "CH340 adapters have failed Tech 2 RX on macOS AppleUSBCHCOM."
        ))
      } else {
        items.append(Tech2AdapterItem(
          kind: .posixSerial(path: path),
          label: "FTDI USB-Serial (\(name))",
          detail: "Native POSIX serial · 19200 8N1",
          recommended: true,
          warning: nil
        ))
      }
    }

    return items
  }

  static func hasKeyspanUsa19hs() -> Bool {
    let matching = IOServiceMatching(kIOUSBDeviceClassName) as NSMutableDictionary
    matching["idVendor"] = 0x06cd
    matching["idProduct"] = 0x0121
    let service = IOServiceGetMatchingService(kIOMainPortDefault, matching)
    if service != 0 {
      IOObjectRelease(service)
      return true
    }
    return false
  }
}

enum Tech2CompanionWorker {
  static func call(_ binary: URL, _ fields: [String: Any], timeout: TimeInterval = 50) throws -> [String: Any] {
    var request = fields
    request["schema"] = 1
    let p = Process(), input = Pipe(), output = Pipe()
    p.executableURL = binary
    p.standardInput = input
    p.standardOutput = output
    p.standardError = FileHandle.nullDevice
    try p.run()
    do {
      try input.fileHandleForWriting.write(contentsOf: JSONSerialization.data(withJSONObject: request))
      try input.fileHandleForWriting.close()
    } catch {
      p.terminate()
      throw error
    }
    let deadline = Date().addingTimeInterval(timeout)
    let lock = NSLock()
    var data = Data(), tooLarge = false
    output.fileHandleForReading.readabilityHandler = { h in
      let b = h.availableData
      lock.lock(); defer { lock.unlock() }
      if data.count + b.count > 2 * 1024 * 1024 {
        tooLarge = true
        if p.isRunning { p.terminate() }
      } else {
        data.append(b)
      }
    }
    while p.isRunning && Date() < deadline { Thread.sleep(forTimeInterval: 0.01) }
    if p.isRunning {
      p.terminate()
      Thread.sleep(forTimeInterval: 0.1)
      if p.isRunning { kill(p.processIdentifier, SIGKILL) }
    }
    p.waitUntilExit()
    output.fileHandleForReading.readabilityHandler = nil
    let tail = output.fileHandleForReading.readDataToEndOfFile()
    lock.lock(); data.append(tail); let bytes = data; let overflow = tooLarge; lock.unlock()
    guard !overflow, bytes.count <= 2 * 1024 * 1024,
      let envelope = try JSONSerialization.jsonObject(with: bytes) as? [String: Any]
    else { throw ShellError.message("Tech 2 companion worker returned an invalid response.") }
    guard envelope["ok"] as? Bool == true,
      let result = envelope["result"] as? [String: Any]
    else { throw ShellError.message(envelope["error"] as? String ?? "Tech 2 companion worker failed.") }
    return result
  }

  /// Drives the Rust `--keyspan-stdio`, `--keyspan-write-stdio`, or `--keyspan-exit-stdio` over Apple `IOUSBHost`.
  static func runKeyspanUsa19hs(
    worker: URL,
    modeArg: String,
    startPayload: [String: Any],
    cancellation: Cancellation,
    onProgress: @escaping (String) -> Void
  ) throws -> [String: Any] {
    let matching = IOServiceMatching(kIOUSBDeviceClassName) as NSMutableDictionary
    matching["idVendor"] = 0x06cd
    matching["idProduct"] = 0x0121
    let service = IOServiceGetMatchingService(kIOMainPortDefault, matching)
    guard service != 0 else {
      throw ShellError.message("Keyspan USA-19HS (06CD:0121) is not connected.")
    }
    defer { IOObjectRelease(service) }

    let dev = try IOUSBHostDevice(__ioService: service, options: [], queue: nil, interestHandler: nil)
    defer { dev.destroy() }
    try dev.__configure(withValue: 2, matchInterfaces: true)

    var ifaceService: io_service_t = 0
    for _ in 0..<20 {
      var iter: io_iterator_t = 0
      if IORegistryEntryCreateIterator(
        service, kIOServicePlane, IOOptionBits(kIORegistryIterateRecursively), &iter
      ) == KERN_SUCCESS {
        while case let entry = IOIteratorNext(iter), entry != 0 {
          if IOObjectConformsTo(entry, "IOUSBHostInterface") != 0 {
            ifaceService = entry
            break
          }
          IOObjectRelease(entry)
        }
        IOObjectRelease(iter)
      }
      if ifaceService != 0 { break }
      Thread.sleep(forTimeInterval: 0.05)
    }
    guard ifaceService != 0 else {
      throw ShellError.message("Keyspan USA-19HS bulk interface (Config 2) did not appear.")
    }
    defer { IOObjectRelease(ifaceService) }

    let iface = try IOUSBHostInterface(__ioService: ifaceService, options: [], queue: nil, interestHandler: nil)
    defer { iface.destroy() }

    let txPipe = try iface.copyPipe(withAddress: 0x01)
    let ctrlPipe = try iface.copyPipe(withAddress: 0x02)
    let rxPipe = try iface.copyPipe(withAddress: 0x81)
    let statusPipe = try iface.copyPipe(withAddress: 0x82)

    let proc = Process()
    proc.executableURL = worker
    proc.arguments = [modeArg]
    let inPipe = Pipe(), outPipe = Pipe()
    proc.standardInput = inPipe
    proc.standardOutput = outPipe
    proc.standardError = FileHandle.nullDevice
    try proc.run()
    defer {
      if proc.isRunning { proc.terminate() }
      proc.waitUntilExit()
    }

    func hexToData(_ hex: String) -> Data {
      var out = Data()
      var idx = hex.startIndex
      while idx < hex.endIndex {
        let next = hex.index(idx, offsetBy: 2)
        if let b = UInt8(hex[idx..<next], radix: 16) { out.append(b) }
        idx = next
      }
      return out
    }
    func dataToHex(_ data: Data) -> String {
      data.map { String(format: "%02x", $0) }.joined()
    }
    func sendEvent(_ dict: [String: Any]) throws {
      var d = try JSONSerialization.data(withJSONObject: dict)
      d.append(0x0a)
      try inPipe.fileHandleForWriting.write(contentsOf: d)
    }

    try sendEvent(startPayload)

    let outHandle = outPipe.fileHandleForReading
    var buf = Data()
    var flashLocked = false
    var exitPhase = false
    var cancelDelivered = false
    while true {
      var lineData: Data?
      while lineData == nil {
        if let nl = buf.firstIndex(of: 0x0a) {
          lineData = buf.subdata(in: 0..<nl)
          buf.removeSubrange(0...nl)
          break
        }
        let chunk = outHandle.availableData
        if chunk.isEmpty { break }
        buf.append(chunk)
      }
      guard let ld = lineData,
        let obj = try JSONSerialization.jsonObject(with: ld) as? [String: Any],
        let action = obj["action"] as? String
      else {
        throw ShellError.message("Tech 2 companion worker ended unexpectedly.")
      }

      let stageForLock = (action == "tx") ? (obj["stage"] as? String ?? "") : ""
      if stageForLock == "erase_sector" || stageForLock == "restore_backup" {
        flashLocked = true
      } else if stageForLock == "exit_download" {
        exitPhase = true
      }

      if !flashLocked && !exitPhase && cancellation.cancelled && action != "done" {
        if (action == "rx" || action == "ctrl_out") && !cancelDelivered {
          cancelDelivered = true
          try? sendEvent(["event": "cancel"])
          continue
        } else if action == "tx" {
          // Never send another pre-erase TX after cancel; wait for rx/exit_download/ctrl_out close/done.
          continue
        }
      }

      switch action {
      case "ctrl_out":
        let raw = hexToData(obj["hex"] as? String ?? "")
        let m = NSMutableData(data: raw)
        var sent = 0
        try ctrlPipe.__sendIORequest(with: m, bytesTransferred: &sent, completionTimeout: 1.0)
        var statusHex = ""
        if obj["read_status"] as? Bool == true {
          let s = NSMutableData(length: 64)!
          var recvd = 0
          try? statusPipe.__sendIORequest(with: s, bytesTransferred: &recvd, completionTimeout: 0.3)
          if recvd > 0 { statusHex = dataToHex(Data(bytes: s.bytes, count: recvd)) }
        }
        try sendEvent(["event": "ctrl_done", "status_hex": statusHex])

      case "tx":
        let stage = obj["stage"] as? String ?? ""
        let chunk = obj["chunk"] as? Int
        let total = obj["total_chunks"] as? Int
        if stage == "enter_download", let att = obj["attempt"] as? Int ?? chunk, let maxA = obj["max_attempts"] as? Int ?? total {
          onProgress("Entering Download Mode (\(att)/\(maxA))…")
        } else if stage == "backup_read", let c = chunk, let t = total {
          let bytes = min(c * 40, 714)
          onProgress("Backing up current card (\(c)/\(t) · \(bytes)/714 bytes)…")
        } else if stage == "read_ssa", let c = chunk, let t = total {
          let bytes = min(c * 40, 714)
          onProgress("Reading 714-byte SSA (\(c)/\(t) · \(bytes)/714 bytes)…")
        } else if stage == "tail_probe", let c = chunk, let t = total {
          onProgress("Checking Saab sector 7 tail (\(c)/\(t))…")
        } else if stage == "erase_sector" {
          onProgress("Erasing SSA flash sector…")
        } else if stage == "poll_erase", let c = chunk {
          onProgress("Waiting for flash erase (poll \(c))…")
        } else if stage == "prepare_write", let c = chunk, let t = total {
          onProgress("Preparing flash write (\(c)/\(t))…")
        } else if stage == "write_ssa", let c = chunk, let t = total {
          let bytes = min(c * 40, 714)
          onProgress("Writing verified SSA (\(c)/\(t) · \(bytes)/714 bytes)…")
        } else if stage == "verify_readback", let c = chunk, let t = total {
          let bytes = min(c * 40, 714)
          onProgress("Verifying 714-byte readback (\(c)/\(t) · \(bytes)/714 bytes)…")
        } else if stage == "exit_download" {
          onProgress("Exiting Download Mode cleanly…")
        }
        let raw = hexToData(obj["hex"] as? String ?? "")
        var off = 0
        while off < raw.count {
          let end = min(off + 64, raw.count)
          let m = NSMutableData(data: raw.subdata(in: off..<end))
          var sent = 0
          try txPipe.__sendIORequest(with: m, bytesTransferred: &sent, completionTimeout: 1.0)
          off = end
        }

      case "rx":
        let timeoutMs = obj["timeout_ms"] as? Double ?? 250.0
        let r = NSMutableData(length: 64)!
        var recvd = 0
        do {
          try rxPipe.__sendIORequest(with: r, bytesTransferred: &recvd, completionTimeout: timeoutMs / 1000.0)
          if recvd > 0 {
            try sendEvent(["event": "rx", "hex": dataToHex(Data(bytes: r.bytes, count: recvd))])
          } else {
            try sendEvent(["event": "rx_timeout"])
          }
        } catch let err as NSError {
          let ucode = UInt32(bitPattern: Int32(truncatingIfNeeded: err.code))
          if ucode == 0xe0004051 || ucode == 0xe00002d6 || ucode == 0xe00002eb {
            try sendEvent(["event": "rx_timeout"])
          } else {
            try sendEvent(["event": "error", "error": "\(err.localizedDescription) (0x\(String(ucode, radix: 16)))"])
          }
        }

      case "done":
        if obj["ok"] as? Bool == true, let result = obj["result"] as? [String: Any] {
          return result
        }
        throw ShellError.message(obj["error"] as? String ?? "Keyspan Tech 2 operation failed.")

      default:
        break
      }
    }
  }
}

final class Tech2CompanionPanel: NSView {
  weak var shell: Shell?

  private let adapterPopup = NSPopUpButton(frame: .zero, pullsDown: false)
  private let adapterHint = NSTextField(wrappingLabelWithString: "")
  private let progressLabel = NSTextField(wrappingLabelWithString: "")
  private let meter = NSProgressIndicator()
  private let imageLabel = NSTextField(labelWithString: "")
  private var sectionTitle: NSTextField!
  private var backToHardwareBtn: ActionButton!
  private var refreshBtn: ActionButton!
  private var toolsBtn: ActionButton!
  private var readBtn: ActionButton!
  private var secondaryBtn: ActionButton!
  private var stopBtn: ActionButton!
  private var exitRecoveryBtn: ActionButton!
  private var exitRecoveryRow: NSStackView!
  private var hardwareRow: NSStackView!
  private var imageRow: NSStackView!
  private var injectBtn: ActionButton!
  private var initBtn: ActionButton!
  private var adapters: [Tech2AdapterItem] = []
  private var currentSsa: Tech2SsaSnapshot?
  private var lastExitUnconfirmed = false
  private var activeCancellation: Cancellation?
  private var activeSecurityJob: SecurityJob?
  private var isWorking = false
  private var isFlashCancelLocked = false
  private let simulation = SlimSimulation()
  private var simTimer: Timer?
  private var importToken: Cancellation?
  private var simMode = false

  private let statusPill = NSTextField(labelWithString: "READY")
  private let vehicleSummary = NSTextField(wrappingLabelWithString: "")
  private let reasonLabel = NSTextField(wrappingLabelWithString: "")
  private let vinValue = NSTextField(labelWithString: "—")
  private let immoValue = NSTextField(labelWithString: "—")
  private let infoValue = NSTextField(labelWithString: "—")
  private let shaValue = NSTextField(labelWithString: "—")
  private let capturedValue = NSTextField(labelWithString: "—")
  private let footerMeta = NSTextField(wrappingLabelWithString: "")
  private var statusCard: NSView!
  private var fields: NSStackView!
  private var detailsBtn: ActionButton!

  private var toggleLogBtn: ActionButton!
  private var pauseBtn: ActionButton!
  private let logScroll = NSScrollView()
  private let logView = NSTextView()
  private var logVisible = false
  private var logExpanded = false
  private var logHeight: NSLayoutConstraint!
  private var console = SlimCompanionLog()
  private var vinObserverId: UUID?
  var isBusy: Bool { isWorking }

  static func slimSelfCheck() -> Bool {
    SlimSimulation.selfCheck() && SlimCompanionLog.selfCheck()
  }

  /// Only exercised in the packaged UI smoke check. Does not discover or open devices.
  func slimLayoutCheck() -> Bool {
    guard !isWorking, !isHiddenOrHasHiddenAncestor, adapters.isEmpty, currentSsa == nil else {
      return false
    }
    window?.contentView?.layoutSubtreeIfNeeded()
    layoutSubtreeIfNeeded()
    let visible: [NSView] = [progressLabel, readBtn, pauseBtn, toggleLogBtn]
      + (simMode ? [imageRow!, injectBtn!, initBtn!, meter, logScroll] : [hardwareRow!, refreshBtn!, toolsBtn!])
    let progress = progressLabel.convert(progressLabel.bounds, to: self)
    let gauge = meter.convert(meter.bounds, to: self)
    return bounds.intersects(progress) && (!simMode || bounds.intersects(gauge)) && visible.allSatisfy { view in
      let rect = view.convert(view.bounds, to: self)
      return !view.isHiddenOrHasHiddenAncestor && rect.width > 0 && rect.height > 0
        && rect.minX >= -1 && rect.maxX <= bounds.width + 1
    } && (readBtn.isEnabled == simMode) && (hardwareRow.isHidden == simMode)
      && (imageRow.isHidden != simMode) && (logScroll.isHidden != simMode)
  }

  func slimShowSimulation() {
    guard !isWorking, adapters.isEmpty, currentSsa == nil, !simMode else { return }
    setSimulationMode(true)
  }

  init(shell: Shell) {
    self.shell = shell
    super.init(frame: .zero)
    buildUI()
    resetHardware()
    vinObserverId = VinPrivacy.observe { [weak self] in
      DispatchQueue.main.async { self?.refreshMaskedVinDisplay() }
    }
    appendLog("Ready. Refresh to find adapters.", .port)
  }
  deinit {
    if let id = vinObserverId { VinPrivacy.removeObserver(id) }
  }
  private func refreshMaskedVinDisplay() {
    guard let snap = currentSsa else { return }
    vinValue.stringValue = snap.vin.map(VinPrivacy.mask) ?? "—"
  }
  required init?(coder: NSCoder) { fatalError() }

  func cancelActiveWork() {
    guard isWorking else { return }
    if simMode {
      importToken?.cancel()
      importToken = nil
      simTimer?.invalidate()
      simTimer = nil
      simulation.stop()
      meter.doubleValue = 0
      setWorking(false, statusText: "Stopped · No current result. The image is unchanged.")
      appendLog("Stopped. Memory read closed.", .sim, .warn)
      return
    }
    if isFlashCancelLocked {
      progressLabel.stringValue = "Flashing — cannot cancel until 714/714 verification finishes."
      appendLog("Cancel deferred until readback verification finishes.", .cleanup, .warn)
      return
    }
    activeCancellation?.cancel()
    _ = activeSecurityJob?.cancel()
    stopBtn.isEnabled = false
    progressLabel.stringValue = "Stop requested · Waiting for the active operation to finish."
    appendLog("Stop requested. Waiting for cleanup.", .cleanup, .warn)
  }

  func leaveWorkspace() {
    if isWorking { cancelActiveWork() }
    guard !isWorking else { return }
    simulation.reset()
    simMode = false
    resetHardware()
    logVisible = false
    logExpanded = false
    logScroll.isHidden = true
    logHeight.constant = 118
    rename(toggleLogBtn, "Expand")
    console = SlimCompanionLog()
    rename(pauseBtn, "Pause")
    clearLog()
  }

  private func resetHardware() {
    discardResult()
    adapters.removeAll()
    adapterPopup.removeAllItems()
    adapterPopup.addItem(withTitle: "No adapter detected")
    adapterHint.stringValue = "Connect a Keyspan USA-19HS or FTDI cable, then choose Refresh."
    adapterHint.textColor = WorkspaceTheme.muted
    progressLabel.stringValue = "Ready · No current read"
    meter.doubleValue = 0
    updateVisualState()
  }

  private func discardResult() {
    currentSsa = nil
    lastExitUnconfirmed = false
    statusCard.isHidden = true
    fields.isHidden = true
    exitRecoveryRow.isHidden = true
    rename(detailsBtn, "Show details")
    for field in [vehicleSummary, reasonLabel, vinValue, immoValue, infoValue, shaValue, capturedValue, footerMeta, statusPill] {
      field.stringValue = ""
    }
    reasonLabel.isHidden = true
  }

  private func rename(_ button: ActionButton, _ value: String) {
    button.title = value
    button.setAccessibilityLabel(value)
  }

  private func cardView(_ content: NSView, paddingH: CGFloat = 16, paddingV: CGFloat = 14) -> NSView {
    let box = NSView()
    box.wantsLayer = true
    box.layer?.backgroundColor = WorkspaceTheme.surface.cgColor
    box.layer?.borderColor = WorkspaceTheme.border.cgColor
    box.layer?.borderWidth = 1
    box.layer?.cornerRadius = 14
    box.addSubview(content)
    content.translatesAutoresizingMaskIntoConstraints = false
    NSLayoutConstraint.activate([
      content.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: paddingH),
      content.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -paddingH),
      content.topAnchor.constraint(equalTo: box.topAnchor, constant: paddingV),
      content.bottomAnchor.constraint(equalTo: box.bottomAnchor, constant: -paddingV),
    ])
    return box
  }

  private func secHeader(_ text: String) -> NSTextField {
    let l = NSTextField(labelWithString: text)
    l.attributedStringValue = NSAttributedString(string: text, attributes: [
      .font: NSFont.systemFont(ofSize: 10, weight: .semibold),
      .foregroundColor: WorkspaceTheme.muted,
      .kern: 1.1,
    ])
    return l
  }

  private func kvBlock(_ key: String, valueField: NSTextField) -> NSStackView {
    let k = NSTextField(labelWithString: key)
    k.font = .systemFont(ofSize: 10, weight: .medium)
    k.textColor = WorkspaceTheme.muted
    valueField.font = .monospacedSystemFont(ofSize: 13.5, weight: .semibold)
    valueField.textColor = foreground
    valueField.isSelectable = true
    let s = NSStackView(views: [k, valueField])
    s.orientation = .vertical
    s.alignment = .leading
    s.spacing = 3
    return s
  }

  private func buildUI() {
    let scroll = NSScrollView()
    scroll.hasVerticalScroller = true
    scroll.autohidesScrollers = true
    scroll.drawsBackground = false
    scroll.contentView = TopAlignedClip()
    scroll.contentView.drawsBackground = false

    let content = HeaderStack()
    content.orientation = .vertical
    content.alignment = .leading
    content.spacing = 12

    func button(_ title: String, width: CGFloat, _ action: @escaping () -> Void) -> ActionButton {
      let control = ActionButton(title, minHeight: 30, action)
      control.quietStyle = true
      control.font = .systemFont(ofSize: 12.5, weight: .medium)
      control.widthAnchor.constraint(equalToConstant: width).isActive = true
      return control
    }
    func row(_ items: [NSView]) -> NSStackView {
      let stack = NSStackView(views: items)
      stack.orientation = .horizontal
      stack.alignment = .centerY
      stack.spacing = 8
      return stack
    }
    func column(_ items: [NSView]) -> NSStackView {
      let stack = NSStackView(views: items)
      stack.orientation = .vertical
      stack.alignment = .leading
      stack.spacing = 10
      for item in items {
        item.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
      }
      return stack
    }

    sectionTitle = secHeader("ADAPTER")
    backToHardwareBtn = button("Back to hardware", width: 132) { [weak self] in
      self?.setSimulationMode(false)
    }
    backToHardwareBtn.isHidden = true
    let titleRow = row([sectionTitle, NSView(), backToHardwareBtn])
    adapterPopup.target = self
    adapterPopup.action = #selector(adapterSelectionChanged)
    adapterPopup.setAccessibilityLabel("Serial adapter")
    adapterPopup.setContentHuggingPriority(.defaultLow, for: .horizontal)
    adapterPopup.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
    refreshBtn = button("Refresh", width: 90) { [weak self] in self?.refreshAdapters() }
    toolsBtn = button("More ▾", width: 86) { [weak self] in self?.showToolsMenu() }
    hardwareRow = row([adapterPopup, refreshBtn, toolsBtn])

    imageLabel.font = .systemFont(ofSize: 13, weight: .semibold)
    imageLabel.textColor = foreground
    imageLabel.lineBreakMode = .byTruncatingTail
    imageLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
    injectBtn = button("Inject binary", width: 125) { [weak self] in self?.pickImage() }
    initBtn = button("Init binary", width: 108) { [weak self] in self?.resetImage() }
    imageRow = row([imageLabel, injectBtn, initBtn])
    adapterHint.font = .systemFont(ofSize: 12)
    adapterHint.textColor = WorkspaceTheme.muted
    progressLabel.font = .systemFont(ofSize: 14, weight: .semibold)
    progressLabel.textColor = WorkspaceTheme.primaryBorder
    progressLabel.setAccessibilityLabel("Current operation")
    meter.style = .bar
    meter.isDisplayedWhenStopped = true
    meter.isIndeterminate = false
    meter.maxValue = Double(SlimSimulation.size)
    meter.controlSize = .small
    meter.heightAnchor.constraint(greaterThanOrEqualToConstant: 8).isActive = true
    meter.setAccessibilityLabel("Simulation progress")
    readBtn = ActionButton("Read Security Status", minHeight: 40) { [weak self] in
      guard let self, !self.isWorking else { return }
      if self.simMode {
        self.runSimulation()
      } else if self.currentSsa?.status == "PRE_AUTH" {
        self.authorizeAndWriteCurrentSnapshot()
      } else {
        self.readFromTech2()
      }
    }
    readBtn.font = .systemFont(ofSize: 14, weight: .semibold)
    readBtn.widthAnchor.constraint(greaterThanOrEqualToConstant: 208).isActive = true
    readBtn.setContentHuggingPriority(.defaultLow, for: .horizontal)
    secondaryBtn = ActionButton("Read Again", minHeight: 40) { [weak self] in
      guard let self, !self.isWorking, !self.simMode else { return }
      if self.currentSsa?.status == "POST_AUTH" {
        self.authorizeAndWriteCurrentSnapshot()
      } else {
        self.readFromTech2()
      }
    }
    secondaryBtn.quietStyle = true
    secondaryBtn.font = .systemFont(ofSize: 13.5, weight: .medium)
    secondaryBtn.widthAnchor.constraint(greaterThanOrEqualToConstant: 138).isActive = true
    secondaryBtn.isHidden = true
    stopBtn = button("Stop and close", width: 136) { [weak self] in self?.cancelActiveWork() }
    let actionRow = row([readBtn, secondaryBtn, stopBtn])
    for group in [actionRow, imageRow!, hardwareRow!] { group.distribution = .fill }
    let sourceCard = cardView(column([titleRow, hardwareRow, imageRow, adapterHint,
                                     progressLabel, meter, actionRow]))

    statusPill.font = .monospacedSystemFont(ofSize: 12, weight: .bold)
    statusPill.textColor = WorkspaceTheme.primaryBorder
    vehicleSummary.font = .systemFont(ofSize: 13.5, weight: .semibold)
    vehicleSummary.textColor = foreground
    reasonLabel.font = .systemFont(ofSize: 12.5)
    reasonLabel.textColor = WorkspaceTheme.muted
    reasonLabel.isHidden = true
    exitRecoveryBtn = button("Exit Download Mode", width: 170) { [weak self] in
      self?.exitDownloadMode()
    }
    exitRecoveryRow = row([exitRecoveryBtn, NSView()])
    exitRecoveryRow.isHidden = true
    footerMeta.font = .systemFont(ofSize: 12)
    footerMeta.textColor = WorkspaceTheme.muted
    detailsBtn = button("Show details", width: 108) { [weak self] in
      guard let self else { return }
      self.fields.isHidden.toggle()
      self.rename(self.detailsBtn, self.fields.isHidden ? "Show details" : "Hide details")
    }
    let statusRow = row([secHeader("CARD STATUS"), statusPill, NSView(), detailsBtn])
    let fieldsRow1 = row([kvBlock("VIN", valueField: vinValue), kvBlock("IMMO CODE", valueField: immoValue),
                          kvBlock("INFO CODE", valueField: infoValue)])
    fieldsRow1.distribution = .fillProportionally
    let fieldsRow2 = row([kvBlock("SHA-256", valueField: shaValue), kvBlock("CAPTURED · ADDRESSING", valueField: capturedValue)])
    fieldsRow2.distribution = .fillProportionally
    fields = column([fieldsRow1, fieldsRow2])
    statusCard = cardView(column([statusRow, vehicleSummary, reasonLabel, exitRecoveryRow, footerMeta, fields]))

    pauseBtn = button("Pause", width: 76) { [weak self] in
      guard let self else { return }
      self.console.pause()
      self.rename(self.pauseBtn, self.console.paused ? "Resume" : "Pause")
      self.renderLog()
    }
    toggleLogBtn = button("Expand", width: 84) { [weak self] in
      guard let self else { return }
      if !self.logVisible {
        self.logVisible = true
        self.logExpanded = true
        self.logScroll.isHidden = false
        self.logHeight.constant = 240
        self.rename(self.toggleLogBtn, "Collapse")
      } else if !self.logExpanded {
        self.logExpanded = true
        self.logHeight.constant = 290
        self.rename(self.toggleLogBtn, "Collapse")
      } else {
        self.logVisible = false
        self.logExpanded = false
        self.logScroll.isHidden = true
        self.logHeight.constant = 118
        self.rename(self.toggleLogBtn, "Expand")
      }
      self.renderLog()
    }
    let copy = button("Copy", width: 62) { [weak self] in self?.copyLog() }
    let clear = button("Clear", width: 62) { [weak self] in self?.clearLog() }
    let logBar = row([secHeader("VERBOSE CONSOLE · UTC"), NSView(), pauseBtn, toggleLogBtn, copy, clear])
    logScroll.hasVerticalScroller = true
    logScroll.autohidesScrollers = true
    logScroll.drawsBackground = true
    logScroll.backgroundColor = WorkspaceTheme.display
    logScroll.wantsLayer = true
    logScroll.layer?.cornerRadius = 8
    logScroll.isHidden = true
    logHeight = logScroll.heightAnchor.constraint(equalToConstant: 118)
    logHeight.isActive = true
    logView.isEditable = false
    logView.isSelectable = true
    logView.drawsBackground = false
    logView.font = .monospacedSystemFont(ofSize: 11.5, weight: .regular)
    logView.textColor = foreground
    logView.textContainerInset = NSSize(width: 8, height: 6)
    logView.autoresizingMask = [.width]
    logView.textContainer?.widthTracksTextView = true
    logView.isVerticallyResizable = true
    logView.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude)
    logView.setAccessibilityLabel("Verbose console in UTC")
    logScroll.documentView = logView
    let logCard = cardView(column([logBar, logScroll]))

    for v in [sourceCard, statusCard!, logCard] {
      content.addArrangedSubview(v)
      v.widthAnchor.constraint(equalTo: content.widthAnchor).isActive = true
    }

    scroll.documentView = content
    content.translatesAutoresizingMaskIntoConstraints = false
    content.widthAnchor.constraint(equalTo: scroll.contentView.widthAnchor).isActive = true
    addSubview(scroll)
    scroll.translatesAutoresizingMaskIntoConstraints = false
    NSLayoutConstraint.activate([
      scroll.leadingAnchor.constraint(equalTo: leadingAnchor),
      scroll.trailingAnchor.constraint(equalTo: trailingAnchor),
      scroll.topAnchor.constraint(equalTo: topAnchor),
      scroll.bottomAnchor.constraint(equalTo: bottomAnchor),
    ])
  }

  private func setSimulationMode(_ enabled: Bool) {
    guard !isWorking, simMode != enabled else { return }
    simMode = enabled
    simulation.reset()
    resetHardware()
    if simMode {
      logVisible = true
      logExpanded = false
      logScroll.isHidden = false
      logHeight.constant = 118
      rename(toggleLogBtn, "Expand")
      adapterHint.stringValue = "Offline simulation · Local memory only. Leaving Simulation discards the image."
      progressLabel.stringValue = "Ready · No hardware, saved card or vehicle result"
      appendLog("Simulation selected. No device connection.", .sim)
    } else {
      logVisible = false
      logExpanded = false
      logScroll.isHidden = true
      logHeight.constant = 118
      rename(toggleLogBtn, "Expand")
      appendLog("Hardware selected. Simulator image discarded.", .port)
    }
    updateVisualState()
  }

  private func pickImage() {
    guard simMode, !isWorking, let window else { return }
    let panel = NSOpenPanel()
    panel.allowsMultipleSelection = false
    panel.canChooseDirectories = false
    panel.canChooseFiles = true
    panel.resolvesAliases = false
    panel.message = "Choose one local 714-byte file for this simulation. Its contents stay in memory."
    appendLog("Choosing a local binary.", .sim)
    let token = Cancellation()
    importToken = token
    setWorking(true, statusText: "Choosing a simulation image…")
    panel.beginSheetModal(for: window) { [weak self] response in
      guard let self, self.importToken === token, self.simMode else { return }
      guard response == .OK, let url = panel.url else {
        self.importToken = nil
        self.setWorking(false, statusText: "Selection cancelled · Image unchanged")
        self.appendLog("Selection cancelled. Image unchanged.", .sim)
        return
      }
      self.progressLabel.stringValue = "Checking the simulation image…"
      DispatchQueue.global(qos: .userInitiated).async { [weak self] in
        guard !token.cancelled else { return }
        let result = Result { try SlimSimulation.load(url) }
        DispatchQueue.main.async { [weak self] in
          guard let self, self.importToken === token, self.simMode, !token.cancelled else { return }
          self.importToken = nil
          switch result {
          case .success(let candidate) where self.simulation.inject(candidate):
            self.meter.doubleValue = 0
            self.setWorking(false, statusText: "Image loaded · Choose Run simulation")
            self.appendLog("Loaded 714 bytes into memory.", .sim)
          case .failure(SlimSimulation.InputError.wrongSize):
            self.setWorking(false, statusText: "Expected exactly 714 bytes · Image unchanged")
            self.appendLog("Invalid file size. Image unchanged.", .sim, .error)
          default:
            self.setWorking(false, statusText: "Choose a readable local file · Image unchanged")
            self.appendLog("Cannot read this file. Image unchanged.", .sim, .error)
          }
        }
      }
    }
  }

  private func resetImage() {
    guard simMode, !isWorking else { return }
    let alert = NSAlert()
    alert.messageText = "Restore the initial image?"
    alert.informativeText = "This replaces the simulator’s in-memory copy with the clean 714-byte fixture. Your file stays unchanged."
    alert.addButton(withTitle: "Init binary")
    alert.addButton(withTitle: "Cancel")
    guard alert.runModal() == .alertFirstButtonReturn, simMode, !isWorking else { return }
    simulation.reset()
    meter.doubleValue = 0
    progressLabel.stringValue = "Initial image restored · Choose Run simulation"
    appendLog("Clean initial image restored.", .sim)
    updateVisualState()
  }

  private func runSimulation() {
    guard simMode, !isWorking, simulation.start() else { return }
    meter.doubleValue = 0
    setWorking(true, statusText: "Reading simulation image · 0 / 714 bytes")
    appendLog("Reading private snapshot.", .sim)
    simTimer = Timer.scheduledTimer(withTimeInterval: 0.085, repeats: true) { [weak self] timer in
      guard let self, self.simTimer === timer, self.simMode, self.isWorking else {
        timer.invalidate()
        return
      }
      switch self.simulation.advance() {
      case .reading(let n):
        self.meter.doubleValue = Double(n)
        self.progressLabel.stringValue = n == SlimSimulation.size
          ? "714 / 714 bytes · Waiting for simulated exit"
          : "Reading simulation image · \(n) / 714 bytes"
        self.appendLog("Validated", .sim, .debug, validated: n)
      case .exit:
        self.progressLabel.stringValue = "Simulated exit acknowledged · Closing"
        self.appendLog("Simulated exit acknowledged.", .sim)
      case .complete:
        timer.invalidate()
        self.simTimer = nil
        self.setWorking(false, statusText: "Simulation complete · 714 bytes · Memory read closed")
        self.appendLog("Memory read closed. No physical result.", .sim)
      case .failed, .idle:
        timer.invalidate()
        self.simTimer = nil
        self.simulation.stop()
        self.setWorking(false, statusText: "Simulation incomplete · No current result")
        self.appendLog("Simulation stopped. No current result.", .sim, .error)
      }
    }
  }

  private func showToolsMenu() {
    guard !simMode, !isWorking, let shell else { return }
    var items: [(String, () -> Void)] = []
    if currentSsa != nil {
      items.append(("Save .bin…", { [weak self] in self?.saveSsaFile() }))
    }
    if currentSsa?.status == "POST_AUTH" || currentSsa?.status == "PRE_AUTH" {
      items.append(("Write loaded \(currentSsa?.statusLabel ?? ".bin") to Tech 2…", { [weak self] in self?.writeToTech2() }))
    }
    items.append(("Write .bin to Tech 2…", { [weak self] in self?.loadBinFile(promptWriteAfterLoad: true) }))
    items.append(("Load .bin to inspect…", { [weak self] in self?.loadBinFile(promptWriteAfterLoad: false) }))
    items.append(("Restore Backup…", { [weak self] in self?.restoreBackupToTech2() }))
    items.append(("Exit Download Mode", { [weak self] in self?.exitDownloadMode() }))
    items.append(("Init Blank (Reset to [INIT-AUTH])…", { [weak self] in self?.initPhysicalTech2() }))
    items.append((VinPrivacy.toggleMenuTitle, { VinPrivacy.toggle() }))
    let recTitle = shell.videoRecorder.isRecording
      ? "Stop test video (\(shell.videoRecorder.elapsedFormatted))"
      : "Record test video…"
    items.append((recTitle, { [weak self] in self?.shell?.videoRecorder.toggle(from: self?.window) }))
    items.append(("Open saved test videos…", { [weak self] in self?.shell?.videoRecorder.revealFolder() }))
    items.append(("Simulation (Offline)", { [weak self] in self?.setSimulationMode(true) }))
    shell.popup(items, anchor: toolsBtn)
  }

  private func updateVisualState() {
    sectionTitle.attributedStringValue = NSAttributedString(
      string: simMode ? "SIMULATION" : "ADAPTER",
      attributes: [
        .font: NSFont.systemFont(ofSize: 10, weight: .semibold),
        .foregroundColor: WorkspaceTheme.muted,
        .kern: 1.1,
      ]
    )
    backToHardwareBtn.isHidden = !simMode
    backToHardwareBtn.isEnabled = !isWorking
    hardwareRow.isHidden = simMode
    imageRow.isHidden = !simMode
    meter.isHidden = !simMode
    refreshBtn.isEnabled = !simMode && !isWorking
    toolsBtn.isEnabled = !simMode && !isWorking
    adapterPopup.isEnabled = !simMode && !isWorking && !adapters.isEmpty
    injectBtn.isEnabled = simMode && !isWorking
    initBtn.isEnabled = simMode && !isWorking
    imageLabel.stringValue = simulation.injected ? "Injected image · 714 bytes" : "Initial image · 714 bytes"

    if simMode {
      rename(readBtn, "Run simulation")
      secondaryBtn.isHidden = true
    } else if let snap = currentSsa {
      if snap.status == "PRE_AUTH" {
        rename(readBtn, "Get Security Access")
        rename(secondaryBtn, "Read Again")
        secondaryBtn.isHidden = false
      } else if snap.status == "POST_AUTH" {
        rename(readBtn, "Read Again")
        rename(secondaryBtn, "Re-authorize…")
        secondaryBtn.isHidden = false
      } else {
        rename(readBtn, "Read Again")
        secondaryBtn.isHidden = true
      }
    } else {
      rename(readBtn, "Read Security Status")
      secondaryBtn.isHidden = true
    }

    let hasAdapter = !adapters.isEmpty
    readBtn.isEnabled = !isWorking && (simMode || hasAdapter)
    readBtn.activeStyle = readBtn.isEnabled
    secondaryBtn.isEnabled = !isWorking && !simMode && hasAdapter
    exitRecoveryRow.isHidden = !lastExitUnconfirmed || isWorking || simMode
    exitRecoveryBtn.isEnabled = !isWorking && !simMode && hasAdapter
    stopBtn.isHidden = !isWorking
    stopBtn.isEnabled = isWorking && !isFlashCancelLocked && (simMode || activeCancellation != nil || activeSecurityJob != nil)
  }

  private func appendLog(_ message: StaticString, _ source: SlimCompanionLog.Source = .panel,
                         _ level: SlimCompanionLog.Level = .info, validated: Int? = nil) {
    console.add(message, source, level, validated: validated)
    renderLog()
  }

  private func appendOperational(_ message: String, _ source: SlimCompanionLog.Source = .panel,
                                 _ level: SlimCompanionLog.Level = .info) {
    console.addOperational(message, source, level)
    renderLog()
  }

  private func beginHardwareConsole(adapter: Tech2AdapterItem, operation: String) {
    if !logExpanded {
      logExpanded = true
      logHeight.constant = 210
      rename(toggleLogBtn, "Collapse")
    }
    appendOperational("\(operation) · adapter=\(adapter.label) · 0x81/0x84 offset=big-endian (ROM-verified)", .port, .info)
  }

  private func renderLog() {
    guard !console.paused else { return }
    logView.string = logExpanded ? console.text : console.tail
    logView.scrollToEndOfDocument(nil)
  }

  private func copyLog() {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(console.text, forType: .string)
    appendLog("Copied console to clipboard.")
  }

  private func clearLog() {
    console.clear()
    logView.string = ""
  }

  private func setWorking(_ working: Bool, statusText: String? = nil) {
    isWorking = working
    if !working { isFlashCancelLocked = false }
    if let statusText { progressLabel.stringValue = statusText }
    updateVisualState()
  }

  func refreshAdapters() {
    guard !simMode, !isWorking else { return }
    appendLog("Looking for supported adapters.", .port)
    discardResult()
    adapters = Tech2AdapterDiscovery.discover()
    adapterPopup.removeAllItems()
    if adapters.isEmpty {
      adapterPopup.addItem(withTitle: "No USB-to-RS232 adapter detected")
      adapterHint.stringValue = "Connect a Keyspan USA-19HS or FTDI cable, then choose Refresh."
      adapterHint.textColor = WorkspaceTheme.muted
      progressLabel.stringValue = "No adapter found"
      appendLog("No supported adapter found.", .port, .warn)
    } else {
      for item in adapters { adapterPopup.addItem(withTitle: item.label) }
      adapterSelectionChanged()
    }
    updateVisualState()
  }

  @objc private func adapterSelectionChanged() {
    guard !simMode, !isWorking else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else { return }
    discardResult()
    progressLabel.stringValue = "Adapter selected · No read started"
    appendLog("Adapter selected. Port not opened.", .port)
    let item = adapters[idx]
    if let warning = item.warning {
      adapterHint.stringValue = warning
      adapterHint.textColor = .systemOrange
    } else {
      adapterHint.stringValue = "\(item.detail) · Tech 2 will briefly restart (~4 s) during read."
      adapterHint.textColor = WorkspaceTheme.muted
    }
  }

  private func showWorkerProgress(_ message: String) {
    guard !simMode, isWorking else { return }
    if message.hasPrefix("Erasing ") || message.hasPrefix("Waiting for flash erase")
      || message.hasPrefix("Preparing flash") || message.hasPrefix("Writing ")
      || message.hasPrefix("Verifying ") || message.hasPrefix("Exiting ")
    {
      if !isFlashCancelLocked {
        isFlashCancelLocked = true
        updateVisualState()
      }
    }
    guard activeCancellation?.cancelled != true || isFlashCancelLocked else { return }
    progressLabel.stringValue = message
    if message.hasPrefix("Reading ") || message.hasPrefix("Backing up ") {
      appendOperational(message, .read, .debug)
    } else if message.hasPrefix("Entering ") {
      appendOperational(message, .port, .info)
    } else if message.hasPrefix("Exiting ") {
      appendOperational(message, .cleanup, .info)
    } else if message.hasPrefix("Verifying ") {
      appendOperational(message, .read, .info)
    } else {
      appendOperational(message, .port, .info)
    }
  }

  private func applySnapshot(_ snap: Tech2SsaSnapshot) {
    currentSsa = snap
    lastExitUnconfirmed = (snap.cleanupConfirmed == false)
    fields.isHidden = true
    rename(detailsBtn, "Show details")
    statusCard.isHidden = false
    statusPill.stringValue = snap.writeVerified ? "VERIFIED ON TECH 2" : snap.statusLabel
    switch snap.status {
    case "PRE_AUTH":
      statusPill.textColor = .systemYellow
    case "POST_AUTH":
      statusPill.textColor = .systemGreen
    case "INIT_AUTH":
      statusPill.textColor = WorkspaceTheme.muted
    default:
      statusPill.textColor = .systemOrange
    }

    vinValue.stringValue = snap.vin.map(VinPrivacy.mask) ?? "—"
    immoValue.stringValue = snap.immoCode ?? (snap.status == "PRE_AUTH" ? "Pending" : "—")
    infoValue.stringValue = snap.infoCode ?? (snap.status == "PRE_AUTH" ? "Pending" : "—")
    shaValue.stringValue = snap.sha256.isEmpty ? "—" : "\(snap.sha256.prefix(12))…"
    let utcFmt = DateFormatter()
    utcFmt.locale = Locale(identifier: "en_US_POSIX")
    utcFmt.timeZone = TimeZone(secondsFromGMT: 0)
    utcFmt.dateFormat = "HH:mm:ss 'UTC'"
    capturedValue.stringValue = "\(utcFmt.string(from: Date())) · big-endian 0x81"

    if let vin = snap.vin {
      vehicleSummary.stringValue = Self.decodeSaabVinHeadline(vin)
    } else {
      vehicleSummary.stringValue = "No vehicle identity in card region"
    }
    let guidance: String
    switch snap.status {
    case "PRE_AUTH":
      guidance = "Security access request ready (\(snap.seedRecords) seeds waiting). Click Get Security Access."
    case "POST_AUTH":
      guidance = snap.writeVerified
        ? "Write verified (714/714) · Tech 2 restarted. Ready to test on vehicle."
        : "Authorization present on card. Continue on Tech 2, or choose Re-authorize… if codes are from a previous session."
    case "INIT_AUTH":
      guidance = "Blank card — collect a Security Access request on the vehicle, then choose Read Again."
    default:
      guidance = snap.reason
    }
    reasonLabel.stringValue = guidance
    reasonLabel.isHidden = guidance.isEmpty

    var meta: [String] = []
    if let ms = snap.elapsedMs { meta.append("\(ms) ms") }
    meta.append("seeds=\(snap.seedRecords) keys=\(snap.filledKeys)")
    if snap.writeVerified { meta.append("714/714 readback matched") }
    if let confirmed = snap.cleanupConfirmed {
      meta.append(confirmed ? "Exit acknowledged" : "Exit unconfirmed")
      meta.append("Port release unverified")
    }
    meta.append("Vehicle authorization unknown")
    footerMeta.stringValue = meta.joined(separator: " · ")

    let digestShort = snap.sha256.isEmpty ? "none" : String(snap.sha256.prefix(12))
    let msText = snap.elapsedMs.map { "\($0) ms" } ?? "n/a"
    appendOperational(
      "Card status: \(snap.statusLabel) · seeds=\(snap.seedRecords) keys=\(snap.filledKeys) · sha256=\(digestShort) · \(msText)",
      .read,
      snap.status == "INVALID" ? .warn : .info
    )
    if let vin = snap.vin {
      appendOperational("Vehicle decoded: \(Self.decodeSaabVinHeadline(vin))", .read, .info)
    }
    if !snap.reason.isEmpty {
      appendOperational("Classification detail: \(snap.reason)", .read, snap.status == "INVALID" ? .warn : .info)
    }
    if let confirmed = snap.cleanupConfirmed {
      appendOperational(
        confirmed ? "Exit acknowledged (8B 56 00 1F)." : "Exit unconfirmed — check handheld before retrying.",
        .cleanup,
        confirmed ? .info : .warn
      )
      appendLog("Port release not independently verified.", .cleanup)
    }

    setWorking(false)
  }

  private func companionWorkerURL() -> URL? {
    shell?.binaries.appendingPathComponent("opensaab-tech2-companion")
  }

  /// State-driven primary/secondary flow: reuses the already-read [PRE-AUTH] or [POST-AUTH]
  /// snapshot without forcing a redundant second read, shows explicit consent, authorizes via
  /// OpenSAAB API, backs up, writes, verifies 714/714 readback, and warm-exits cleanly.
  private func authorizeAndWriteCurrentSnapshot() {
    guard !simMode, !isWorking, let snap = currentSsa,
      (snap.readyForProcessing || snap.status == "POST_AUTH"),
      let shell = shell, let worker = companionWorkerURL()
    else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let outDir = shell.state.appendingPathComponent("tech2-companion", isDirectory: true)
    let carHeadline = snap.vin.map(Self.decodeSaabVinHeadline) ?? "Unknown vehicle"
    let isPostAuth = (snap.status == "POST_AUTH")

    let confirm = NSAlert()
    confirm.messageText = isPostAuth
      ? "Re-authorize [POST-AUTH] via OpenSAAB?"
      : "Get Security Access (OpenSAAB API)?"
    let stateNote = isPostAuth
      ? "Status: [POST-AUTH] (codes may be stale from a previous session; seeds=\(snap.seedRecords), keys=\(snap.filledKeys))"
      : "Collected seeds: \(snap.seedRecords) unfilled ([PRE-AUTH])"
    confirm.informativeText =
      "Vehicle: \(carHeadline)\nVIN: \(snap.vin.map(VinPrivacy.mask) ?? "—")\n\(stateNote)\nAdapter: \(selected.label)\n\nClicking Authorize & Write will send this 714-byte snapshot to OpenSAAB (no operator password; retained up to 24h), verify the [POST-AUTH] reply, save a local backup, write to your Tech 2, verify all 714 bytes by readback, and warm-exit cleanly."
    confirm.addButton(withTitle: isPostAuth ? "Re-authorize & Write" : "Authorize & Write (OpenSAAB)")
    confirm.addButton(withTitle: "Allow Bojer fallback")
    confirm.addButton(withTitle: "Cancel")
    let choice = confirm.runModal()
    guard choice == .alertFirstButtonReturn || choice == .alertSecondButtonReturn else {
      progressLabel.stringValue = "Cancelled before authorization"
      appendLog("Cancelled at confirmation.", .service, .warn)
      return
    }
    let allowFallback = (choice == .alertSecondButtonReturn)
    continueAutoAuthAndWrite(
      preSnap: snap,
      selected: selected,
      allowFallback: allowFallback,
      worker: worker,
      securityWorker: shell.securityWorker,
      outDir: outDir
    )
  }

  /// One-button automated flow:
  /// 1. Read 714-byte SSA from physical Tech 2 (+ auto warm exit)
  /// 2. Display decoded Saab vehicle data & confirm one-tap consent
  /// 3. Authorize via default OpenSAAB service (no operator password)
  /// 4. Re-enter Download Mode, back up, erase, write, verify 714/714 readback, and auto warm exit
  private func runAutoSecurityAccess() {
    guard !simMode, !isWorking, let shell = shell, let worker = companionWorkerURL() else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let cancel = Cancellation()
    activeCancellation = cancel
    let outDir = shell.state.appendingPathComponent("tech2-companion", isDirectory: true)
    let stamp = Int(Date().timeIntervalSince1970)
    let readFile = outDir.appendingPathComponent("ssa_auto_read_\(stamp).bin").path

    discardResult()
    setWorking(true, statusText: "Step 1/3 · Reading Tech 2 via \(selected.label)…")
    beginHardwareConsole(adapter: selected, operation: "Auto Security Access (Step 1/3 read)")

    DispatchQueue.global(qos: .userInitiated).async {
      let readResult = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-stdio",
            startPayload: ["event": "start", "hold_download_mode": false, "output_path": readFile],
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          return try Tech2CompanionWorker.call(worker, [
            "op": "read_posix_serial",
            "port": path,
            "hold_download_mode": false,
            "output_path": readFile,
          ], timeout: 55)
        }
      }

      DispatchQueue.main.async {
        self.activeCancellation = nil
        guard !cancel.cancelled else { self.readStopped(); return }
        switch readResult {
        case .failure(let err):
          self.setWorking(false, statusText: "Auto Security Access stopped: \(err.localizedDescription)")
          self.appendLog("Read failed. Check the handheld and cable.", .read, .error)
          shell.showError(err.localizedDescription)
        case .success(let readData):
          guard let snap = Tech2SsaSnapshot.parse(readData) else {
            self.setWorking(false, statusText: "Invalid SSA summary from worker.")
            return
          }
          self.applySnapshot(snap)
          let carHeadline = snap.vin.map(Self.decodeSaabVinHeadline) ?? "Unknown vehicle"
          self.appendLog("Read complete.", .read)

          guard snap.readyForProcessing || snap.status == "POST_AUTH" else {
            self.progressLabel.stringValue = "Card is \(snap.statusLabel) — collect a fresh security request on the car first."
            shell.showError("Read \(snap.statusLabel): \(snap.reason).\n\nConnect the Tech 2 to the vehicle to collect a fresh security request first.")
            return
          }

          let isPostAuth = (snap.status == "POST_AUTH")
          // Present decoded car data & confirm one-tap OpenSAAB authorize + verified write-back.
          let confirm = NSAlert()
          confirm.messageText = isPostAuth
            ? "Card shows [POST-AUTH] — send to OpenSAAB API anyway?"
            : "Authorize & write Security Access?"
          let stateNote = isPostAuth
            ? "Status: [POST-AUTH] (codes may be stale from a previous session; seeds=\(snap.seedRecords), keys=\(snap.filledKeys))"
            : "Collected seeds: \(snap.seedRecords) unfilled ([PRE-AUTH])"
          confirm.informativeText =
            "Vehicle: \(carHeadline)\nVIN: \(snap.vin.map(VinPrivacy.mask) ?? "—")\n\(stateNote)\nAdapter: \(selected.label)\n\nClicking Authorize & Write will send this 714-byte snapshot to OpenSAAB (no operator password; retained up to 24h), verify the [POST-AUTH] reply, save a local backup, write to your Tech 2, verify all 714 bytes by readback, and warm-exit cleanly."
          confirm.addButton(withTitle: isPostAuth ? "Send to OpenSAAB API anyway" : "Authorize & Write (OpenSAAB)")
          confirm.addButton(withTitle: "Allow Bojer fallback")
          confirm.addButton(withTitle: "Cancel")
          let choice = confirm.runModal()
          guard choice == .alertFirstButtonReturn || choice == .alertSecondButtonReturn else {
            self.progressLabel.stringValue = "Read complete · Cancelled before authorization"
            self.appendLog("Cancelled at confirmation.", .service, .warn)
            return
          }
          let allowFallback = (choice == .alertSecondButtonReturn)
          self.continueAutoAuthAndWrite(
            preSnap: snap,
            selected: selected,
            allowFallback: allowFallback,
            worker: worker,
            securityWorker: shell.securityWorker,
            outDir: outDir
          )
        }
      }
    }
  }

  private func continueAutoAuthAndWrite(
    preSnap: Tech2SsaSnapshot,
    selected: Tech2AdapterItem,
    allowFallback: Bool,
    worker: URL,
    securityWorker: URL,
    outDir: URL
  ) {
    let job = SecurityJob()
    let cancel = Cancellation()
    activeSecurityJob = job
    activeCancellation = cancel
    let beforeB64 = preSnap.ssaBase64
    let payload: [String: Any] = ["REQUEST_VERSION": 1, "SSA_DATA": beforeB64]
    let secret = SecurityService.credential
    let stamp = Int(Date().timeIntervalSince1970)
    let backupFile = outDir.appendingPathComponent("ssa_auto_prewrite_backup_\(stamp).bin").path

    setWorking(true, statusText: "Step 2/3 · Authorizing via OpenSAAB…")
    appendLog("Processing started.", .service)

    DispatchQueue.global(qos: .userInitiated).async {
      // Step 2: OpenSAAB API (+ optional fallback) + strict Rust reply validation
      let authResult = Result<([String: Any], String), Error> {
        var endpoint = "https://relevant-diann-djfremen2-c013cdc3.koyeb.app/api/process"
        for index in 0..<2 {
          let reply = try SecurityHTTP.request(
            endpoint: endpoint,
            payload: payload,
            password: index == 0 ? secret : nil,
            accessPassword: secret,
            worker: securityWorker,
            job: job
          )
          let decision = try SecurityWorker.call(securityWorker, [
            "op": "http_result",
            "status": reply.status,
            "network": reply.network,
            "primary": index == 0,
            "allow_fallback": allowFallback,
            "cancelled": job.cancelled,
            "password": secret,
          ])
          switch decision["action"] as? String {
          case "fallback":
            guard let next = decision["endpoint"] as? String else {
              throw ShellError.message("Fallback endpoint missing.")
            }
            endpoint = next
            DispatchQueue.main.async {
              self.progressLabel.stringValue = "Step 2/3 · Primary unavailable · Trying Bojer fallback…"
              self.appendLog("Using the approved fallback.", .service, .warn)
            }
          case "unauthorized":
            throw ShellError.message("Security service rejected this request (HTTP 401).")
          case "validate":
            guard let responseObj = try JSONSerialization.jsonObject(with: reply.body) as? [String: Any] else {
              throw ShellError.message("Security service returned invalid JSON.")
            }
            let validated = try Tech2CompanionWorker.call(worker, [
              "op": "validate_reply",
              "before_base64": beforeB64,
              "response": responseObj,
            ], timeout: 15)
            return (validated, index == 0 ? "OpenSAAB" : "Bojer")
          default:
            var msg = decision["message"] as? String ?? "Security request failed."
            if let bodyObj = try? JSONSerialization.jsonObject(with: reply.body) as? [String: Any],
              let detail = bodyObj["detail"] as? String
            {
              let reqId = (bodyObj["request_id"] as? String).map { " [\($0)]" } ?? ""
              msg += " Server: \(detail)\(reqId)"
            }
            throw ShellError.message(msg)
          }
        }
        throw ShellError.message("Security processing did not produce a verified response.")
      }

      switch authResult {
      case .failure(let err):
        DispatchQueue.main.async {
          self.activeSecurityJob = nil
          self.activeCancellation = nil
          self.setWorking(false, statusText: "Authorization stopped: \(err.localizedDescription)")
          self.appendLog("Processing failed.", .service, .error)
          self.shell?.showError(err.localizedDescription)
        }
        return

      case .success(let (validated, provider)):
        guard let postSnap = Tech2SsaSnapshot.parse(validated) else {
          DispatchQueue.main.async {
            self.activeSecurityJob = nil
            self.activeCancellation = nil
            self.setWorking(false, statusText: "Could not parse validated response.")
          }
          return
        }
        DispatchQueue.main.async {
          self.activeSecurityJob = nil
          self.currentSsa = postSnap
          self.immoValue.stringValue = postSnap.immoCode ?? "—"
          self.infoValue.stringValue = postSnap.infoCode ?? "—"
          self.statusPill.stringValue = "[POST-AUTH]"
          self.statusPill.textColor = .systemGreen
          self.progressLabel.stringValue = "Step 3/3 · Verified \(provider) · Writing to Tech 2…"
          self.appendLog("Response verified. Continuing.", .service)
        }

        if cancel.cancelled {
          DispatchQueue.main.async {
            self.activeCancellation = nil
            self.applySnapshot(postSnap)
            self.progressLabel.stringValue = "Cancelled before write-back · [POST-AUTH] preserved locally"
            self.appendLog("Cancelled before write.", .service, .warn)
          }
          return
        }

        // Step 3: Re-enter Download Mode, backup, erase, write, verify 714/714 readback, auto warm exit
        let writeResult = Result<[String: Any], Error> {
          switch selected.kind {
          case .keyspanUsa19hs:
            return try Tech2CompanionWorker.runKeyspanUsa19hs(
              worker: worker,
              modeArg: "--keyspan-write-stdio",
              startPayload: [
                "event": "start",
                "ssa_base64": postSnap.ssaBase64,
                "expected_pre_base64": beforeB64,
                "backup_path": backupFile,
              ],
              cancellation: cancel
            ) { msg in
              DispatchQueue.main.async { self.showWorkerProgress(msg) }
            }
          case .posixSerial(let path):
            return try Tech2CompanionWorker.call(worker, [
              "op": "write_posix_serial",
              "port": path,
              "ssa_base64": postSnap.ssaBase64,
              "expected_pre_base64": beforeB64,
              "backup_path": backupFile,
            ], timeout: 420)
          }
        }

        DispatchQueue.main.async {
          self.activeCancellation = nil
          switch writeResult {
          case .failure(let err):
            self.applySnapshot(postSnap)
            self.progressLabel.stringValue = "Write stopped: \(err.localizedDescription)"
            self.appendLog("Write failed. Check the handheld and cable.", .port, .error)
            self.shell?.showError(err.localizedDescription)
          case .success(let writeData):
            guard let verified = Tech2SsaSnapshot.parse(writeData) else {
              self.setWorking(false, statusText: "Write finished but summary could not be parsed.")
              return
            }
            self.applySnapshot(verified)
            self.progressLabel.stringValue = verified.writeVerified ? "Write verified · Check the handheld" : "Write unconfirmed · Check the handheld"
            self.appendLog("Guided operation finished.", .service)
          }
        }
      }
    }
  }

  private func readStopped() {
    discardResult()
    setWorking(false, statusText: "Read stopped · Check the handheld and cable before retrying.")
    appendLog("Read cancelled. Exit and release unconfirmed.", .cleanup, .warn)
  }

  private func readFromTech2() {
    guard !simMode, !isWorking, let worker = companionWorkerURL() else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell?.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let cancel = Cancellation()
    activeCancellation = cancel
    discardResult()
    setWorking(true, statusText: "Reading card via \(selected.label)…")
    beginHardwareConsole(adapter: selected, operation: "Read from Tech 2 only")

    let outDir = shell?.state.appendingPathComponent("tech2-companion", isDirectory: true)
    let stamp = Int(Date().timeIntervalSince1970)
    let outFile = outDir?.appendingPathComponent("ssa_read_\(stamp).bin").path

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          var startMsg: [String: Any] = ["event": "start", "hold_download_mode": false]
          if let outFile { startMsg["output_path"] = outFile }
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-stdio",
            startPayload: startMsg,
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          var req: [String: Any] = ["op": "read_posix_serial", "port": path, "hold_download_mode": false]
          if let outFile { req["output_path"] = outFile }
          return try Tech2CompanionWorker.call(worker, req, timeout: 55)
        }
      }
      DispatchQueue.main.async {
        self.activeCancellation = nil
        guard !cancel.cancelled else { self.readStopped(); return }
        switch result {
        case .failure(let err):
          self.lastExitUnconfirmed = true
          self.statusCard.isHidden = false
          self.setWorking(false, statusText: "Read stopped · Exit and release unconfirmed. Check the handheld and cable.")
          self.appendLog("Read failed. Exit and release unconfirmed.", .read, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let data):
          guard let snap = Tech2SsaSnapshot.parse(data) else {
            self.setWorking(false, statusText: "Invalid SSA summary from worker.")
            return
          }
          self.applySnapshot(snap)
          self.progressLabel.stringValue = snap.cleanupConfirmed == true
            ? "Read complete · Exit acknowledged"
            : "Read returned · Exit unconfirmed. Check the handheld and cable."
          self.appendLog("Read complete.", .read)
        }
      }
    }
  }

  private func initPhysicalTech2() {
    guard !simMode, !isWorking, let worker = companionWorkerURL() else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell?.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let alert = NSAlert()
    alert.messageText = "Init Physical Tech 2 (Reset to [INIT-AUTH])?"
    alert.informativeText =
      "Adapter: \(selected.label)\n\nWrites 714 bytes of 0xFF through the verified write sequence (matching NoMoreGlobal hardware reset), verifies Saab sector 7 tail is blank, saves an automatic pre-erase backup, confirms 714/714 readback as [INIT-AUTH], and warm-exits."
    alert.addButton(withTitle: "Init Physical Tech 2")
    alert.addButton(withTitle: "Cancel")
    guard alert.runModal() == .alertFirstButtonReturn else { return }

    let cancel = Cancellation()
    activeCancellation = cancel
    guard let outDir = shell?.state.appendingPathComponent("tech2-companion", isDirectory: true) else {
      shell?.showError("Cannot determine durable backup directory; write aborted.")
      return
    }
    let stamp = Int(Date().timeIntervalSince1970)
    let backupFile = outDir.appendingPathComponent("ssa_init_prewrite_backup_\(stamp).bin").path
    let blankB64 = Data(repeating: 0xff, count: 714).base64EncodedString()

    setWorking(true, statusText: "Initializing physical Tech 2 via \(selected.label)…")
    beginHardwareConsole(adapter: selected, operation: "Init physical Tech 2 (reset to [INIT-AUTH])")

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          let startMsg: [String: Any] = ["event": "start", "ssa_base64": blankB64, "backup_path": backupFile]
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-write-stdio",
            startPayload: startMsg,
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          let req: [String: Any] = ["op": "write_posix_serial", "port": path, "ssa_base64": blankB64, "backup_path": backupFile]
          return try Tech2CompanionWorker.call(worker, req, timeout: 420)
        }
      }
      DispatchQueue.main.async {
        self.activeCancellation = nil
        switch result {
        case .failure(let err):
          self.setWorking(false, statusText: "Init stopped: \(err.localizedDescription)")
          self.appendLog("Init failed. Check the handheld and cable.", .port, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let data):
          guard let verified = Tech2SsaSnapshot.parse(data) else {
            self.setWorking(false, statusText: "Init finished but summary could not be parsed.")
            return
          }
          self.applySnapshot(verified)
          self.progressLabel.stringValue = verified.writeVerified
            ? "Physical Tech 2 initialized to [INIT-AUTH] (714/714 verified)"
            : "Init returned · Check the handheld"
          self.appendLog("Physical Init verified.", .port)
        }
      }
    }
  }

  private func writeToTech2() {
    guard !simMode, !isWorking, let snap = currentSsa,
      (snap.status == "POST_AUTH" || snap.status == "PRE_AUTH"),
      let worker = companionWorkerURL()
    else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell?.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]

    let alert = NSAlert()
    alert.messageText = snap.status == "POST_AUTH"
      ? "Write verified [POST-AUTH] SSA to Tech 2?"
      : "Write [PRE-AUTH] SSA to Tech 2?"
    alert.informativeText =
      "Adapter: \(selected.label)\nVIN: \(snap.vin.map(VinPrivacy.mask) ?? "—")\nImmo: \(snap.immoCode ?? "—") · Info: \(snap.infoCode ?? "—")\nSHA-256: \(snap.sha256.prefix(16))…\n\nOpenSAAB will enter Download Mode, save an automatic local backup, write the 714-byte SSA region, verify all 714 bytes by readback, and warm-exit back to the Saab OS.\n\nKeep the Tech 2 powered on and do not unplug the cable."
    alert.addButton(withTitle: "Write & verify")
    alert.addButton(withTitle: "Cancel")
    guard alert.runModal() == .alertFirstButtonReturn else { return }

    let cancel = Cancellation()
    activeCancellation = cancel
    guard let outDir = shell?.state.appendingPathComponent("tech2-companion", isDirectory: true) else {
      shell?.showError("Cannot determine durable backup directory; write aborted.")
      return
    }
    let stamp = Int(Date().timeIntervalSince1970)
    let backupFile = outDir.appendingPathComponent("ssa_prewrite_backup_\(stamp).bin").path
    let ssaB64 = snap.ssaBase64

    setWorking(true, statusText: "Writing verified SSA via \(selected.label)…")
    beginHardwareConsole(adapter: selected, operation: "Write SSA to Tech 2")

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          let startMsg: [String: Any] = ["event": "start", "ssa_base64": ssaB64, "backup_path": backupFile]
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-write-stdio",
            startPayload: startMsg,
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          let req: [String: Any] = ["op": "write_posix_serial", "port": path, "ssa_base64": ssaB64, "backup_path": backupFile]
          return try Tech2CompanionWorker.call(worker, req, timeout: 420)
        }
      }
      DispatchQueue.main.async {
        self.activeCancellation = nil
        switch result {
        case .failure(let err):
          self.setWorking(false, statusText: "Write stopped: \(err.localizedDescription)")
          self.appendLog("Write failed. Check the handheld and cable.", .port, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let data):
          guard let verified = Tech2SsaSnapshot.parse(data) else {
            self.setWorking(false, statusText: "Write finished but summary could not be parsed.")
            return
          }
          self.applySnapshot(verified)
          let ms = verified.elapsedMs ?? 0
          self.progressLabel.stringValue = verified.writeVerified ? "Write verified in \(ms) ms · Check the handheld" : "Write unconfirmed · Check the handheld"
          self.appendLog("Write operation finished.", .port)
        }
      }
    }
  }

  private func restoreBackupToTech2() {
    guard !simMode, !isWorking, let worker = companionWorkerURL() else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell?.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let panel = NSOpenPanel()
    panel.title = "Select 714-byte Backup (.bin) to Restore to Tech 2"
    panel.allowsMultipleSelection = false
    panel.canChooseDirectories = false
    panel.canChooseFiles = true
    if let outDir = shell?.state.appendingPathComponent("tech2-companion", isDirectory: true),
      FileManager.default.fileExists(atPath: outDir.path)
    {
      panel.directoryURL = outDir
    }
    guard panel.runModal() == .OK, let url = panel.url else { return }
    let raw: Data
    do {
      raw = try Data(contentsOf: url)
    } catch {
      shell?.showError("Cannot read backup file: \(error.localizedDescription)")
      return
    }
    guard raw.count == 714 else {
      shell?.showError("Expected a 714-byte SSA backup file (got \(raw.count) bytes).")
      return
    }
    let alert = NSAlert()
    alert.messageText = "Restore Backup to Physical Tech 2?"
    alert.informativeText =
      "Adapter: \(selected.label)\nBackup file: \(url.lastPathComponent)\n\nOpenSAAB will verify the Saab card sector 7 tail, preserve the original backup untouched, write all 714 bytes back to the Tech 2, verify 714/714 readback, and warm-exit cleanly."
    alert.addButton(withTitle: "Restore & verify")
    alert.addButton(withTitle: "Cancel")
    guard alert.runModal() == .alertFirstButtonReturn else { return }

    let cancel = Cancellation()
    activeCancellation = cancel
    let backupB64 = raw.base64EncodedString()
    let backupPath = url.path

    setWorking(true, statusText: "Restoring backup via \(selected.label)…")
    beginHardwareConsole(adapter: selected, operation: "Restore backup to Tech 2")

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          let startMsg: [String: Any] = [
            "event": "start",
            "ssa_base64": backupB64,
            "backup_path": backupPath,
            "restore_backup": true,
          ]
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-write-stdio",
            startPayload: startMsg,
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          let req: [String: Any] = [
            "op": "write_posix_serial",
            "port": path,
            "ssa_base64": backupB64,
            "backup_path": backupPath,
            "restore_backup": true,
          ]
          return try Tech2CompanionWorker.call(worker, req, timeout: 420)
        }
      }
      DispatchQueue.main.async {
        self.activeCancellation = nil
        switch result {
        case .failure(let err):
          self.setWorking(false, statusText: "Restore stopped: \(err.localizedDescription)")
          self.appendLog("Restore failed. Check the handheld and cable.", .port, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let data):
          guard let verified = Tech2SsaSnapshot.parse(data) else {
            self.setWorking(false, statusText: "Restore finished but summary could not be parsed.")
            return
          }
          self.applySnapshot(verified)
          self.progressLabel.stringValue = verified.writeVerified
            ? "Backup restored and verified 714/714 · Check the handheld"
            : "Restore returned · Check the handheld"
          self.appendLog("Backup restore verified.", .port)
        }
      }
    }
  }

  private func exitDownloadMode() {
    guard !simMode, !isWorking, let worker = companionWorkerURL() else { return }
    let idx = adapterPopup.indexOfSelectedItem
    guard idx >= 0, idx < adapters.count else {
      shell?.showError("Select a connected USB-to-RS232 adapter first.")
      return
    }
    let selected = adapters[idx]
    let cancel = Cancellation()
    activeCancellation = cancel
    setWorking(true, statusText: "Requesting exit…")
    beginHardwareConsole(adapter: selected, operation: "Exit Download Mode (8B 56 01 1E)")

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<[String: Any], Error> {
        switch selected.kind {
        case .keyspanUsa19hs:
          return try Tech2CompanionWorker.runKeyspanUsa19hs(
            worker: worker,
            modeArg: "--keyspan-exit-stdio",
            startPayload: ["event": "start"],
            cancellation: cancel
          ) { msg in
            DispatchQueue.main.async { self.showWorkerProgress(msg) }
          }
        case .posixSerial(let path):
          return try Tech2CompanionWorker.call(worker, ["op": "exit_posix_serial", "port": path], timeout: 15)
        }
      }
      DispatchQueue.main.async {
        self.activeCancellation = nil
        switch result {
        case .failure(let err):
          self.setWorking(false, statusText: "Warm exit failed: \(err.localizedDescription)")
          self.appendLog("Exit failed.", .cleanup, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let res):
          let ack = res["ack_confirmed"] as? Bool ?? false
          let ms = res["elapsed_ms"] as? Int ?? 0
          if ack { self.lastExitUnconfirmed = false }
          let note = ack ? "Warm exit ACK confirmed (\(ms) ms) · Check the handheld" : "Warm exit sent (\(ms) ms, no ACK)"
          self.setWorking(false, statusText: note)
          self.appendLog(ack ? "Exit acknowledged." : "Exit unconfirmed.", .cleanup, ack ? .info : .warn)
        }
      }
    }
  }

  private func loadBinFile(promptWriteAfterLoad: Bool = false) {
    guard !simMode, !isWorking, let worker = companionWorkerURL(), let win = shell?.window else { return }
    let panel = NSOpenPanel()
    panel.canChooseFiles = true
    panel.canChooseDirectories = false
    panel.allowsMultipleSelection = false
    panel.message = promptWriteAfterLoad
      ? "Select a 714-byte SSA .bin or 32 MB Tech 2 master BIN to write to your Tech 2."
      : "Select a 714-byte SSA .bin or 32 MB Tech 2 master BIN to inspect."
    panel.beginSheetModal(for: win) { resp in
      guard resp == .OK, let url = panel.url, !self.simMode, !self.isWorking,
            self.shell?.workspaceMode == .physicalTech2 else { return }
      self.discardResult()
      self.setWorking(true, statusText: "Inspecting local file…")
      DispatchQueue.global(qos: .userInitiated).async {
        let result = Result {
          try Tech2CompanionWorker.call(worker, ["op": "inspect_bin", "path": url.path], timeout: 15)
        }
        DispatchQueue.main.async {
          switch result {
          case .failure(let err):
            self.setWorking(false, statusText: "Could not load file: \(err.localizedDescription)")
            self.appendLog("Could not open file.", .file, .error)
            self.shell?.showError(err.localizedDescription)
          case .success(let data):
            guard let snap = Tech2SsaSnapshot.parse(data) else {
              self.setWorking(false, statusText: "Invalid file inspection result.")
              return
            }
            self.applySnapshot(snap)
            self.progressLabel.stringValue = "Loaded \(url.lastPathComponent) · \(snap.statusLabel)"
            self.appendLog("Inspection complete.", .file)
            if promptWriteAfterLoad {
              if snap.status == "POST_AUTH" || snap.status == "PRE_AUTH" {
                self.writeToTech2()
              } else if snap.status == "INIT_AUTH" {
                self.initPhysicalTech2()
              } else {
                self.shell?.showError("File is \(snap.statusLabel) (\(snap.reason)) and cannot be written to a Tech 2.")
              }
            }
          }
        }
      }
    }
  }

  private func processSecurityData() {
    guard !simMode, !isWorking, let snap = currentSsa,
      (snap.readyForProcessing || snap.status == "POST_AUTH"),
      let shell = shell, let worker = companionWorkerURL()
    else { return }

    let isPostAuth = (snap.status == "POST_AUTH")
    let alert = NSAlert()
    alert.messageText = isPostAuth ? "Re-authorize [POST-AUTH] with OpenSAAB?" : "Authorize with OpenSAAB?"
    let postNote = isPostAuth
      ? "Note: This card already contains [POST-AUTH] codes (possibly from a previous session; seeds=\(snap.seedRecords), keys=\(snap.filledKeys)).\n\n"
      : ""
    alert.informativeText =
      postNote + "Send the collected VIN and 714-byte SSA to OpenSAAB? No operator password is required. OpenSAAB retains security-request data for up to 24 hours and operational metrics for up to 7 days.\n\nOptionally allow one fallback to Bojer (sas.mysaab.info) if OpenSAAB is unreachable or returns 500/502/503/504. The OpenSAAB primary-service header is never forwarded to Bojer."
    alert.addButton(withTitle: "OpenSAAB only")
    alert.addButton(withTitle: "Allow fallback")
    alert.addButton(withTitle: "Cancel")
    let choice = alert.runModal()
    guard choice == .alertFirstButtonReturn || choice == .alertSecondButtonReturn else { return }
    let allowFallback = (choice == .alertSecondButtonReturn)

    let job = SecurityJob()
    activeSecurityJob = job
    let securityWorker = shell.securityWorker
    let beforeB64 = snap.ssaBase64
    let payload: [String: Any] = ["REQUEST_VERSION": 1, "SSA_DATA": beforeB64]
    let secret = SecurityService.credential

    setWorking(true, statusText: "Authorizing via OpenSAAB…")
    appendLog("Processing started.", .service)

    DispatchQueue.global(qos: .userInitiated).async {
      let result = Result<([String: Any], String), Error> {
        var endpoint = "https://relevant-diann-djfremen2-c013cdc3.koyeb.app/api/process"
        for index in 0..<2 {
          let reply = try SecurityHTTP.request(
            endpoint: endpoint,
            payload: payload,
            password: index == 0 ? secret : nil,
            accessPassword: secret,
            worker: securityWorker,
            job: job
          )
          let decision = try SecurityWorker.call(securityWorker, [
            "op": "http_result",
            "status": reply.status,
            "network": reply.network,
            "primary": index == 0,
            "allow_fallback": allowFallback,
            "cancelled": job.cancelled,
            "password": secret,
          ])
          switch decision["action"] as? String {
          case "fallback":
            guard let next = decision["endpoint"] as? String else {
              throw ShellError.message("Fallback endpoint missing.")
            }
            endpoint = next
            DispatchQueue.main.async {
              self.progressLabel.stringValue = "Primary unavailable · Trying Bojer fallback…"
              self.appendLog("Using the approved fallback.", .service, .warn)
            }
          case "unauthorized":
            throw ShellError.message("Security service rejected this request (HTTP 401).")
          case "validate":
            guard let responseObj = try JSONSerialization.jsonObject(with: reply.body) as? [String: Any] else {
              throw ShellError.message("Security service returned invalid JSON.")
            }
            let validated = try Tech2CompanionWorker.call(worker, [
              "op": "validate_reply",
              "before_base64": beforeB64,
              "response": responseObj,
            ], timeout: 15)
            return (validated, index == 0 ? "OpenSAAB" : "Bojer")
          default:
            var msg = decision["message"] as? String ?? "Security request failed."
            if let bodyObj = try? JSONSerialization.jsonObject(with: reply.body) as? [String: Any],
              let detail = bodyObj["detail"] as? String
            {
              let reqId = (bodyObj["request_id"] as? String).map { " [\($0)]" } ?? ""
              msg += " Server: \(detail)\(reqId)"
            }
            throw ShellError.message(msg)
          }
        }
        throw ShellError.message("Security processing did not produce a verified response.")
      }

      DispatchQueue.main.async {
        self.activeSecurityJob = nil
        switch result {
        case .failure(let err):
          self.setWorking(false, statusText: "Authorization stopped: \(err.localizedDescription)")
          self.appendLog("Processing failed.", .service, .error)
          self.shell?.showError(err.localizedDescription)
        case .success(let (validated, provider)):
          guard let postSnap = Tech2SsaSnapshot.parse(validated) else {
            self.setWorking(false, statusText: "Could not parse validated response.")
            return
          }
          self.applySnapshot(postSnap)
          self.progressLabel.stringValue = "Verified [POST-AUTH] via \(provider) · Ready to Write & Verify to Tech 2"
          self.appendLog("Response verified.", .service)
        }
      }
    }
  }

  private func saveSsaFile() {
    guard !simMode, !isWorking, let snap = currentSsa, let raw = Data(base64Encoded: snap.ssaBase64),
      let win = shell?.window
    else { return }
    let panel = NSSavePanel()
    let prefix = snap.status == "POST_AUTH" ? "ssa_postauth" : "ssa_preauth"
    panel.nameFieldStringValue = "\(prefix)_\(snap.sha256.prefix(8)).bin"
    panel.message = "Save the 714-byte SSA binary."
    panel.beginSheetModal(for: win) { resp in
      guard resp == .OK, let url = panel.url, !self.simMode, !self.isWorking,
            self.shell?.workspaceMode == .physicalTech2 else { return }
      do {
        try raw.write(to: url, options: .atomic)
        self.appendLog("File saved.", .file)
        self.progressLabel.stringValue = "Saved \(url.lastPathComponent) (714 bytes)"
      } catch {
        self.shell?.showError("Cannot save SSA file: \(error.localizedDescription)")
      }
    }
  }

  private static func decodeSaabVinHeadline(_ vin: String) -> String {
    let chars = Array(vin.uppercased())
    guard chars.count == 17 else { return vin }
    let yearMap: [Character: String] = [
      "R": "1994", "S": "1995", "T": "1996", "V": "1997", "W": "1998", "X": "1999",
      "Y": "2000", "1": "2001", "2": "2002", "3": "2003", "4": "2004", "5": "2005",
      "6": "2006", "7": "2007", "8": "2008", "9": "2009", "A": "2010", "B": "2011",
    ]
    let year = yearMap[chars[9]] ?? ""
    let model: String = switch chars[3] {
    case "D": "Saab 900 / OG 9-3"
    case "E": "Saab 9-5"
    case "F": "Saab 9-3"
    case "G": "Saab 9-5 NG"
    case "C": "Saab 9000"
    default: "Saab"
    }
    let body: String = switch chars[5] {
    case "4": "Sedan"
    case "5": "SportCombi"
    case "7": "Convertible"
    case "3": "3-Door"
    default: ""
    }
    let engine: String = switch chars[7] {
    case "S": "2.0T (B207)"
    case "Y": "2.0T Aero (B207R)"
    case "U": "2.8T V6 (B284)"
    case "H": "2.0T (B205)"
    case "G": "2.3T Aero (B235R)"
    case "E": "2.3t (B235E)"
    case "W": "1.9 TiD"
    case "D": "2.0/2.3 (T5)"
    default: ""
    }
    let trans: String = switch chars[6] {
    case "5": "5MT"
    case "6": "6MT"
    case "9": "5AT"
    case "1": "6AT"
    case "8": "4AT"
    default: ""
    }
    let parts = [year, model, body, engine, trans].filter { !$0.isEmpty }
    return parts.isEmpty ? vin : parts.joined(separator: " · ")
  }
}

extension Shell {
  func applyWorkspaceMode(_ mode: WorkspaceMode) {
    guard showingHome, !busy, session == nil, companionPanel?.isBusy != true else { return }
    showingHome = false
    landing.isHidden = true
    landing.subviews.forEach { $0.removeFromSuperview() }
    homeSettings = nil
    homeDiagnostics = nil
    body.isHidden = false
    workspaceMode = mode
    let physical = mode == .physicalTech2
    if physical && companionPanel == nil {
      let panel = Tech2CompanionPanel(shell: self)
      companionPanel = panel
      main.addArrangedSubview(panel)
      panel.widthAnchor.constraint(equalTo: main.widthAnchor).isActive = true
      panel.heightAnchor.constraint(greaterThanOrEqualToConstant: 420).isActive = true
    }
    // Discovery is an explicit action. Merely choosing a mode starts no worker.
    workspaceArea.isHidden = physical
    companionPanel?.isHidden = !physical
    workspaceTitleLabel?.stringValue = physical ? "Physical Tech 2" : "Tech 2 Emulator"
    workspaceSectionLabel?.stringValue = physical ? "COMPANION" : "WORKSPACE"
    modesButton?.title = physical ? "Done" : "Modes"
    modesButton?.setAccessibilityLabel(modesButton?.title)
    expandButton?.isHidden = physical
    window.minSize = NSSize(width: physical ? 660 : 500, height: 600)
    if physical && window.frame.width < 660 {
      window.setContentSize(NSSize(width: 660, height: window.contentView!.frame.height))
    }
    arrange()
    if !physical { refresh() }
    window.recalculateKeyViewLoop()
    window.makeFirstResponder(physical ? modesButton : connect)
  }
}
