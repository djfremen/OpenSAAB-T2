// SPDX-License-Identifier: MPL-2.0
import AppKit

let shellProgramName = Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String
  ?? "OpenSAAB \(shellVersion) \(shellArchitectureLabel)"

extension ActionButton {
  func drawMode(_ symbol: String) {
    let lines = title.components(separatedBy: "\n")
    let icon = NSImage(systemSymbolName: symbol, accessibilityDescription: nil)?
      .withSymbolConfiguration(NSImage.SymbolConfiguration(pointSize: 24, weight: .medium)
        .applying(.init(paletteColors: [WorkspaceTheme.primaryBorder])))
    if let icon {
      let origin = NSPoint(x: 37 - icon.size.width / 2, y: bounds.midY - icon.size.height / 2)
      icon.draw(in: NSRect(origin: origin, size: icon.size), from: .zero,
                operation: .sourceOver, fraction: 1, respectFlipped: true, hints: nil)
    }
    let style = NSMutableParagraphStyle()
    style.lineBreakMode = .byTruncatingTail
    for (index, line) in lines.prefix(2).enumerated() {
      let top = index == 0
      let y = bounds.midY + ((top == isFlipped) ? -22 : 3)
      (line as NSString).draw(in: NSRect(x: 72, y: y, width: bounds.width - 115, height: 23), withAttributes: [
        .paragraphStyle: style, .font: NSFont.systemFont(ofSize: top ? 17 : 13, weight: top ? .semibold : .regular),
        .foregroundColor: top ? foreground : WorkspaceTheme.muted])
    }
    ("›" as NSString).draw(in: NSRect(x: bounds.maxX - 32, y: bounds.midY - 16, width: 20, height: 32),
      withAttributes: [.font: NSFont.systemFont(ofSize: 24), .foregroundColor: WorkspaceTheme.muted])
  }
}

extension Shell {
  func displayLanding(preview: Bool) {
    window.minSize = NSSize(width: 500, height: 600)
    showingHome = true
    body.isHidden = true
    landing.isHidden = false
    landing.subviews.forEach { $0.removeFromSuperview() }
    let column = NSStackView()
    column.orientation = .vertical
    column.alignment = .leading
    column.spacing = 12
    column.translatesAutoresizingMaskIntoConstraints = false
    landing.addSubview(column)
    let preferred = column.widthAnchor.constraint(equalToConstant: 508)
    preferred.priority = NSWindowSizing.preferred
    NSLayoutConstraint.activate([
      column.centerXAnchor.constraint(equalTo: landing.centerXAnchor),
      column.centerYAnchor.constraint(equalTo: landing.centerYAnchor),
      column.widthAnchor.constraint(lessThanOrEqualToConstant: 508),
      column.widthAnchor.constraint(lessThanOrEqualTo: landing.widthAnchor, constant: -64), preferred
    ])
    func add(_ view: NSView, gap: CGFloat = 12) {
      column.addArrangedSubview(view)
      view.widthAnchor.constraint(equalTo: column.widthAnchor).isActive = true
      column.setCustomSpacing(gap, after: view)
    }
    let mark = NSImageView()
    mark.image = NSImage(contentsOf: Bundle.main.resourceURL!.appendingPathComponent("opensaab.png"))
    mark.imageScaling = .scaleProportionallyUpOrDown
    mark.widthAnchor.constraint(equalToConstant: 38).isActive = true
    mark.heightAnchor.constraint(equalToConstant: 38).isActive = true
    let name = label(shellProgramName, size: 14)
    name.font = .systemFont(ofSize: 14, weight: .medium)
    name.textColor = WorkspaceTheme.muted
    let brand = NSStackView(views: [mark, name, NSView()])
    brand.alignment = .centerY
    add(brand, gap: 26)
    let heading = label(preview ? "Developer Preview" : "Choose a mode")
    heading.font = .systemFont(ofSize: 28, weight: .bold)
    add(heading, gap: preview ? 8 : 20)
    let first: ActionButton
    if preview {
      let date = Bundle.main.object(forInfoDictionaryKey: "OpenSAABReleaseDate") as? String ?? "Unavailable"
      let stamp = label("Version date  ·  " + date)
      stamp.textColor = WorkspaceTheme.muted
      add(stamp, gap: 26)
      let help = label("Help improve OpenSAAB")
      help.font = .systemFont(ofSize: 17, weight: .semibold)
      add(help, gap: 6)
      add(label("If something goes wrong, choose Diagnostics → Report issue. Tell us what happened and what you expected. You can review your report before sending it.", size: 15), gap: 24)
      first = ActionButton("Continue", minHeight: 46) { [weak self] in self?.displayLanding(preview: false) }
      add(first)
    } else {
      func mode(_ name: String, _ detail: String, _ icon: String, _ target: WorkspaceMode) -> ActionButton {
        let button = ActionButton(name + "\n" + detail, minHeight: 82) { [weak self] in
          self?.applyWorkspaceMode(target)
        }
        button.modeIcon = icon
        button.setAccessibilityLabel(name)
        button.setAccessibilityHelp(detail)
        return button
      }
      first = mode("Tech 2 Emulator", "Connect an adapter or run offline", "desktopcomputer", .emulator)
      add(first)
      add(mode("Physical Tech 2", "Read status and write Security Access", "cable.connector", .physicalTech2), gap: 22)
      let diagnostics = ActionButton("Diagnostics", minHeight: 40) { [weak self] in self?.diagnosticsMenu() }
      let settings = ActionButton("Settings", minHeight: 40) { [weak self] in
        guard let self else { return }
        self.popup(self.settingsEntries(), anchor: self.homeSettings)
      }
      diagnostics.quietStyle = true
      settings.quietStyle = true
      homeDiagnostics = diagnostics
      homeSettings = settings
      let tools = stack([diagnostics, settings])
      tools.spacing = 12
      add(tools)
    }
    window.recalculateKeyViewLoop()
    window.makeFirstResponder(first)
  }

  func settingsEntries() -> [(String, () -> Void)] {
    [
      ("Firmware selection", { self.firmwareDialog() }),
      ("Import runtime folder", { self.importDialog() }),
      ("Adapter & advanced tools", {
        if self.showingHome { self.applyWorkspaceMode(.emulator) }
        guard !self.showingHome && self.workspaceMode == .emulator else { return }
        self.window.contentView?.layoutSubtreeIfNeeded()
        self.bluetoothTools()
      }),
      ("AI control (MCP)", { self.mcpControl() }),
      ("Firmware controls help", { self.controlsHelp() }),
      ("About / Support", { self.projectSupport() })
    ]
  }

  func diagnosticsMenu() {
    let recTitle = videoRecorder.isRecording
      ? "Stop test video (\(videoRecorder.elapsedFormatted))"
      : "Record test video…"
    popup([
      (recTitle, { self.videoRecorder.toggle(from: self.window) }),
      (VinPrivacy.toggleMenuTitle, { VinPrivacy.toggle() }),
      ("Open saved test videos…", { self.videoRecorder.revealFolder() }),
      ("Saved DTC reports", { self.savedDtcReports() }),
      ("Emulator console", { self.textDialog("Emulator console",
        String((self.session?.consoleText ?? self.lastConsole).suffix(10000))) }),
      ("Report issue", { self.reportIssue() })
    ], anchor: showingHome ? homeDiagnostics : appMenuButton)
  }

  func returnToModes() {
    guard !showingHome, !quitting else { return }
    if let panel = companionPanel, panel.isBusy {
      let prompt = NSAlert()
      prompt.messageText = "Stop the current operation?"
      prompt.informativeText = "The reader must finish cleanup before you can leave."
      prompt.addButton(withTitle: "Stop operation")
      prompt.addButton(withTitle: "Stay here")
      guard prompt.runModal() == .alertFirstButtonReturn else { return }
      panel.cancelActiveWork()
      guard !panel.isBusy else { return }
    }
    guard !busy, securityJob == nil, bluetoothWorkflow == nil, downloadTask == nil else {
      status.stringValue = "Finish or cancel the active operation before changing modes."
      return
    }
    if session != nil {
      let prompt = NSAlert()
      prompt.messageText = "Stop emulation and return to modes?"
      prompt.informativeText = "The adapter will be released before you leave."
      prompt.addButton(withTitle: "Stop and return")
      prompt.addButton(withTitle: "Keep running")
      if prompt.runModal() == .alertFirstButtonReturn { stop { self.returnToModes() } }
      return
    }
    if workspaceMode == .physicalTech2, let panel = companionPanel {
      panel.leaveWorkspace()
      main.removeArrangedSubview(panel)
      panel.removeFromSuperview()
      companionPanel = nil
      workspaceMode = .emulator
      workspaceArea.isHidden = false
      expandButton?.isHidden = false
    }
    expanded = false
    keypadVisible = false
    displayLanding(preview: false)
  }
}

// Above content hugging, below the AppKit window-size priority of 500.
// Otherwise a panel's preferred size pulls a resized window back to that size.
enum NSWindowSizing {
  static let preferred = NSLayoutConstraint.Priority(rawValue: 490)
}
