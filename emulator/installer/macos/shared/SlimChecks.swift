// SPDX-License-Identifier: MPL-2.0
import AppKit

/// A disposable profile and offscreen window. Never opens a transport, picker or app data directory.
enum SlimChecks {
  static func run(output: URL, binaries: URL, catalog: URL) throws {
    let app = NSApplication.shared
    app.setActivationPolicy(.prohibited)
    let state = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try fm.createDirectory(at: state, withIntermediateDirectories: false)
    defer { try? fm.removeItem(at: state) }
    try fm.createDirectory(at: output, withIntermediateDirectories: true)
    let shell = try Shell(state: state, binaries: binaries, catalog: catalog)
    shell.checkingLayout = true
    shell.applicationDidFinishLaunching(Notification(name: NSApplication.didFinishLaunchingNotification))
    defer { shell.window.orderOut(nil); if shell.lockFD >= 0 { close(shell.lockFD) } }
    let root = shell.window.contentView!
    func check(_ value: Bool, _ message: String) throws {
      guard value else { throw ShellError.message("Check failed · " + message) }
      print("PASS " + message)
    }
    func control(_ name: String) throws -> ActionButton {
      root.layoutSubtreeIfNeeded()
      guard let button = DesignChecks.views(root).compactMap({ $0 as? ActionButton }).first(where: {
        $0.title.components(separatedBy: "\n").first == name && !$0.isHiddenOrHasHiddenAncestor
      }), button.isEnabled, button.bounds.width > 0, button.bounds.height > 0,
          root.bounds.insetBy(dx: -1, dy: -1).contains(button.convert(button.bounds, to: root))
      else { throw ShellError.message("Missing or clipped action · " + name) }
      return button
    }
    func snapshot(_ name: String) throws {
      root.layoutSubtreeIfNeeded()
      guard let bitmap = root.bitmapImageRepForCachingDisplay(in: root.bounds) else {
        throw ShellError.message("Cannot capture " + name)
      }
      root.cacheDisplay(in: root.bounds, to: bitmap)
      try bitmap.representation(using: .png, properties: [:])?.write(
        to: output.appendingPathComponent(name + ".png"), options: .withoutOverwriting)
      print("Layout \(name)  \(Int(root.bounds.width)) × \(Int(root.bounds.height))")
    }
    try check(shell.window.title == shellProgramName && shellProgramName.contains(shellVersion) &&
              shellProgramName.contains("Apple Silicon"), shellProgramName)
    try check(try OpenSAABVideoRecorder.selfCheck(tempDir: state.appendingPathComponent("video-check"), shell: shell),
              "Private test video recorder and VIN privacy self-check")
    try check(shell.showingHome && shell.body.isHidden && shell.store.selected == nil &&
              shell.firmwareWindow == nil, "No card, adapter or setup required at launch")
    try snapshot("preview")
    try control("Continue").invoke()
    try snapshot("modes")
    try check(try control("Tech 2 Emulator").bounds.width >= 450, "Mode titles fit at desktop width")
    _ = try control("Diagnostics")
    _ = try control("Settings")
    try control("Tech 2 Emulator").invoke()
    try snapshot("emulator")
    _ = try control("Connect and start")
    _ = try control("Run without an adapter")
    try check(!shell.showingHome && !shell.railPanel.isHidden && shell.companionPanel == nil,
              "Emulator opens with no reader")
    try control("Modes").invoke()
    for (name, width, height) in [("wide", 1060, 740), ("compact", 660, 580)] {
      shell.window.setContentSize(NSSize(width: width, height: height))
      shell.arrange()
      try control("Physical Tech 2").invoke()
      guard let panel = shell.companionPanel else { throw ShellError.message("Missing companion") }
      try snapshot("reader-" + name)
      try check(shell.workspaceArea.isHidden && shell.railPanel.isHidden && panel.slimLayoutCheck(),
                name + " reader idle, no selected adapter, no emulator controls")
      panel.slimShowSimulation()
      try snapshot("simulation-" + name)
      try check(panel.slimLayoutCheck(), name + " simulator, progress and console")
      if name == "wide" {
        try control("Run simulation").invoke()
        try check(panel.isBusy, "Simulation acquired the reader")
        try control("Stop and close").invoke()
        try check(!panel.isBusy, "Stop cancelled the read")
        try control("Clear").invoke()
        try control("Pause").invoke()
        try control("Run simulation").invoke()
        let limit = Date().addingTimeInterval(6)
        while panel.isBusy && Date() < limit {
          RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
        guard let log = DesignChecks.views(panel).compactMap({ $0 as? NSTextView })
            .first(where: { $0.accessibilityLabel() == "Verbose console in UTC" }) else {
          throw ShellError.message("Missing console")
        }
        try check(!panel.isBusy && log.string.isEmpty, "Pause freezes display during read")
        try control("Resume").invoke()
        try check(log.string.contains("Simulated exit acknowledged") &&
                  log.string.contains("Memory read closed"), "Resume shows exit and cleanup")
        try control("Expand").invoke()
        try check(log.string.contains("40/714 bytes") && log.string.contains("714/714 bytes"),
                  "Expanded console includes first and final progress")
        try snapshot("simulation-complete")
        try control("Clear").invoke()
        try check(log.string.isEmpty, "Cleared console")
      }
      try control("Done").invoke()
      try check(shell.showingHome && !panel.isBusy, name + " reader released")
    }
    shell.window.setContentSize(NSSize(width: 500, height: 580))
    shell.arrange()
    try snapshot("modes-small")
    try check(try control("Physical Tech 2").bounds.width >= 400, "Mode titles fit at compact width")
    try control("Tech 2 Emulator").invoke()
    try snapshot("emulator-small")
    _ = try control("Modes")
    try check(!shell.railPanel.isHidden && shell.companionPanel == nil &&
              !shell.workspaceArea.isHidden && shell.lcd.bounds.height >= 159, "Compact emulator restored")
    try DesignChecks.layouts(shell: shell, output: output)
    let example = state.appendingPathComponent("example.bin")
    let model = SlimSimulation()
    for size in [0, 713, 714, 715, 1428] {
      let fixture = Data((0..<size).map { UInt8(truncatingIfNeeded: 51 + $0 * 7 + $0 / 256) })
      try fixture.write(to: example)
      do {
        let candidate = try SlimSimulation.load(example)
        try check(size == 714 && model.inject(candidate), "Imported local 714-byte file")
      } catch SlimSimulation.InputError.wrongSize {
        try check(size != 714, "Rejected \(size)-byte file")
      }
      try check(try Data(contentsOf: example) == fixture, "Original file unchanged")
    }
    try check(model.injected, "Malformed replacement preserves previous image")
    model.reset()
    try check(Tech2CompanionPanel.slimSelfCheck(), "Synthetic import, cancellation, reset, read and bounded console")
    try check(shell.session == nil && shell.bluetoothWorkflow == nil && shell.securityJob == nil &&
              shell.firmwareWindow == nil && shell.companionPanel == nil,
              "No active workers or firmware dialog")
  }
}
