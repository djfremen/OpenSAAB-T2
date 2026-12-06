// SPDX-License-Identifier: MPL-2.0
import SwiftUI
import UniformTypeIdentifiers
import UIKit

// Labels and encoder values come from the Android reference contract at build time.
struct ProductContract: Decodable {
    struct Layout: Decodable {
        struct Palette: Decodable { let background, foreground, button, border: String }
        let colors: Palette
    }
    let labels: [String:String]
    struct MenuRow: Decodable, Identifiable { let id, label: String }
    struct Menus: Decodable { let actions, app, advanced: [MenuRow] }
    let vlinker_bench_test: [String: String]?
    // Decode the labels this renderer consumes. Other platforms can add nested
    // transport metadata without making the shared interface unreadable on iOS.
    struct AdapterStartup: Decodable {
        let select_adapter, vlinker_label, cancel, identified, ready: String; let usb_bridge_label: String?
    }
    let adapter_startup: AdapterStartup?
    let menus: Menus
    struct GestureScrolling: Decodable {
        let preference_key, label, natural_description, directional_description: String
        let default_natural: Bool
        let natural, directional: [String:String]
        func key(swipeUp: Bool, natural enabled: Bool) -> String? {
            (enabled ? natural : directional)[swipeUp ? "up" : "down"]
        }
    }
    let gesture_scrolling: GestureScrolling
    struct Branding: Decodable { struct Support: Decodable { let button, title, message, external, donate, close, wait, url, community_label, community_url, community_message: String }; let support: Support }
    let branding: Branding
    let key_encoders: [String:UInt8]
    let layout: Layout
    var available: Bool {
        let names = ["connect", "offline", "firmware", "keypad", "actions", "console", "stop", "expand", "restore"]
        let keys = ["S1", "S2", "S3", "S4", "EXIT", "ENTER", "UP", "DOWN", "LEFT", "RIGHT", "HELP", "YES", "NO"] + (0...9).map { "F" + String($0) }
        return names.allSatisfy { !(labels[$0] ?? "").isEmpty }
            && keys.allSatisfy { key_encoders[$0] != nil }
            && [menus.actions, menus.app, menus.advanced].allSatisfy { !$0.isEmpty && Set($0.map(\.id)).count == $0.count && $0.allSatisfy { !$0.label.isEmpty } }
            && URL(string: branding.support.url)?.scheme == "https"
            && !gesture_scrolling.preference_key.isEmpty && !gesture_scrolling.label.isEmpty
            && [gesture_scrolling.natural, gesture_scrolling.directional].allSatisfy {
                Set($0.keys) == Set(["up", "down"]) && Set($0.values) == Set(["UP", "DOWN"])
            }
    }
    static var embeddedData: Data {
        guard let pointer = opensaab_interface_contract() else { return Data() }
        defer { opensaab_free_string(pointer) }
        return Data(String(cString: pointer).utf8)
    }
    static func load(resourceURL: URL?, embedded: Data = embeddedData) -> Self {
        // A relocated test host can lose its bundle resource. Never trap, or
        // substitute independently maintained keys/labels for the shared contract.
        if let resourceURL, let data = try? Data(contentsOf: resourceURL), data == embedded,
           let value = try? JSONDecoder().decode(Self.self, from: data), value.available { return value }
        if let value = try? JSONDecoder().decode(Self.self, from: embedded), value.available { return value }
        return Self(labels: [:], vlinker_bench_test: nil, adapter_startup: nil, menus: Menus(actions: [], app: [], advanced: []), gesture_scrolling: GestureScrolling(preference_key: "naturalScrolling", label: "", natural_description: "", directional_description: "", default_natural: false, natural: [:], directional: [:]), branding: Branding(support: Branding.Support(button: "", title: "", message: "", external: "", donate: "", close: "", wait: "", url: "", community_label: "", community_url: "", community_message: "")), key_encoders: [:], layout: Layout(colors: Layout.Palette(background: "#000000", foreground: "#ffffff", button: "#000000", border: "#ffffff")))
    }
    static let current = load(resourceURL: Bundle.main.url(forResource: "interface-contract", withExtension: "json"))
}
private extension Color {
    init(hex: String) {
        let n = UInt64(hex.dropFirst(), radix: 16) ?? 0
        self.init(red: Double((n >> 16) & 255)/255, green: Double((n >> 8) & 255)/255, blue: Double(n & 255)/255)
    }
}
private let contract = ProductContract.current
struct ApprovedLogo: View {
    static func load(url: URL?) -> UIImage? {
        url.flatMap { UIImage(contentsOfFile: $0.path) }
    }
    private static let image = load(url: Bundle.main.url(forResource: "OpenSAABLogo", withExtension: "png"))
    var body: some View {
        if let image = Self.image { Image(uiImage: image).resizable().scaledToFit() }
        else { Text("OpenSAAB").font(.caption).accessibilityLabel("OpenSAAB logo unavailable") }
    }
}
private let themeBackground = Color(hex: contract.layout.colors.background)
private let themeForeground = Color(hex: contract.layout.colors.foreground)
private let panel = Color(hex: contract.layout.colors.button)
private let themeBorder = Color(hex: contract.layout.colors.border)

struct ProductSurface: ViewModifier {
    func body(content: Content) -> some View {
        content.background(themeBackground.ignoresSafeArea())
            .foregroundStyle(themeForeground)
            .toolbarBackground(themeBackground, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarColorScheme(.dark, for: .navigationBar)
    }
}

struct ProductBrandHeader: View {
    let subtitle: String
    var compact = false
    var body: some View {
        HStack(spacing: 10) {
            ApprovedLogo().frame(width: compact ? 32 : 48, height: compact ? 32 : 48)
                .accessibilityLabel("OpenSAAB logo").accessibilityIdentifier("opensaab-logo")
            VStack(alignment: .leading) {
                Text("OpenSAAB " + ProductModel.version + " ARM64").font(.headline)
                Text(subtitle).font(.caption)
            }
        }
    }
}

struct SoftKey: ButtonStyle {
    var primary = false
    var active = false
    var compact = false
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: compact ? 13 : 14, weight: .semibold))
            .frame(maxWidth: .infinity, minHeight: compact ? 32 : 36)
            .contentShape(Rectangle())
            .foregroundStyle(themeForeground)
            .background(primary ? Color(red: 0.125, green: 0.361, blue: 0.514) : active ? Color(red: 0.15, green: 0.25, blue: 0.35) : panel)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).stroke(primary || active ? Color(red: 0.263, green: 0.510, blue: 0.667) : themeBorder))
            .opacity(configuration.isPressed ? 0.65 : 1)
    }
}
private enum Sheet: String, Identifiable {
    case keypad, actions, appMenu, console, setup, library, reports, supportReport, advanced, system, security, updates, about, reset, help, vehicle, hscan
    var id: String { rawValue }
}

// A responder behind the display receives hardware presses without participating
// in touch hit testing. Modal text fields keep their own responder and key events.
struct FirmwareKeyboard: UIViewRepresentable {
    let active: Bool
    let send: (String) -> Void
    func makeUIView(context: Context) -> KeyboardView { KeyboardView() }
    func updateUIView(_ view: KeyboardView, context: Context) {
        view.send = send
        view.active = active
        view.updateFocus()
    }
    final class KeyboardView: UIView {
        var active = false
        var send: (String) -> Void = { _ in }
        override var canBecomeFirstResponder: Bool { active }
        override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? { nil }
        override func didMoveToWindow() { super.didMoveToWindow(); updateFocus() }
        func updateFocus() {
            if active, window != nil {
                if !isFirstResponder { becomeFirstResponder() }
            } else {
                if isFirstResponder { resignFirstResponder() }
            }
        }
        override var keyCommands: [UIKeyCommand]? {
            guard active else { return nil }
            return [UIKeyCommand.inputUpArrow, UIKeyCommand.inputDownArrow,
                    UIKeyCommand.inputLeftArrow, UIKeyCommand.inputRightArrow,
                    UIKeyCommand.inputEscape, "\r", "\n", "\u{3}"].map { input in
                let command = UIKeyCommand(input: input, modifierFlags: [], action: #selector(command(_:)))
                command.wantsPriorityOverSystemBehavior = true
                return command
            }
        }
        @objc private func command(_ command: UIKeyCommand) {
            guard active, let input = command.input else { return }
            switch input {
            case UIKeyCommand.inputUpArrow: send("UP")
            case UIKeyCommand.inputDownArrow: send("DOWN")
            case UIKeyCommand.inputLeftArrow: send("LEFT")
            case UIKeyCommand.inputRightArrow: send("RIGHT")
            case UIKeyCommand.inputEscape: send("EXIT")
            case "\r", "\n", "\u{3}": send("ENTER")
            default: break
            }
        }

    }
}

struct SessionView: View {
    @ObservedObject var model: EmulatorModel
    @ObservedObject private var features: ProductModel
    @ObservedObject private var connection: VehicleConnectionModel
    @StateObject private var vlinkerBench = VlinkerBenchModel()
    init(model: EmulatorModel) {self.model=model;self.features=model.product;self.connection=model.connection}
    @State private var expanded = false
    @State private var showKeypad = false
    @State private var sheet: Sheet?
    @State private var importing = false
    @State private var component = "card.bin"
    @State private var changeFirmware = false
    @State private var selectAfterDismiss = false
    @State private var confirmClear = false
    @State private var support = false
    @State private var password = ""
    @State private var rememberPassword = false
    @AppStorage(ProductContract.current.gesture_scrolling.preference_key)
    private var naturalScrolling = ProductContract.current.gesture_scrolling.default_natural
    @FocusState private var reportEditing: Bool
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    private var keyboardActive: Bool {
        model.running && !model.stopping && sheet == nil && !changeFirmware && !support
            && features.healthReason == nil && features.error == nil && model.error == nil
            && scenePhase == .active
    }

    var body: some View {
        if contract.available { workspaceBody }
        else {
            VStack(spacing: 16) {
                Text("OpenSAAB could not load its interface").font(.headline)
                Text("Close and reopen the app. If this persists, reinstall the app while preserving your saved files.")
            }.padding()
        }
    }
    private var workspaceBody: some View {
        GeometryReader { geometry in
            let wide = geometry.size.width >= 720 && geometry.size.width > geometry.size.height
            VStack(spacing: 6) {
                if expanded { HStack {
                    Text("OpenSAAB " + ProductModel.version + " ARM64").font(.headline)
                    Spacer()
                    Button { sheet = .appMenu } label: { Image(systemName: "ellipsis") }
                        .accessibilityLabel("App menu").accessibilityIdentifier("app-menu")
                    Button(expanded ? (contract.labels["restore"] ?? "") : (contract.labels["expand"] ?? "")) { expanded.toggle() }
                        .font(.caption).accessibilityIdentifier("expand")
                }.frame(height: 40) }
                if wide {
                    HStack(alignment: .top, spacing: 12) {
                        if !expanded { ScrollView { header }.frame(width: 248) }
                        workspace
                    }
                } else {
                    if !expanded { header.fixedSize(horizontal: false, vertical: true) }
                    workspace
                }
                Button(contract.branding.support.button) {
                    if model.running { model.error = contract.branding.support.wait } else { support = true }
                }
                    .font(.system(size: 12)).frame(maxWidth: .infinity, minHeight: 28)
            }.padding(8).background(themeBackground).foregroundStyle(themeForeground)
        }
        .sheet(item: $sheet, onDismiss: {
            if selectAfterDismiss { selectAfterDismiss = false; selectFirmware() }
        }) { selected in
            NavigationStack {
                Group {
                    switch selected {
                    case .keypad: keypad
                    case .actions: actions
                    case .appMenu: appMenu
                    case .help: controlsHelp
                    case .hscan: VlinkerBenchView(model: vlinkerBench, blocked: model.running || model.stopping || features.busy || connection.busy, hscanOnly: true, onReports: { sheet = .reports })
                    case .vehicle: vehicleDetails.task { await features.refresh() }
                    case .console: ScrollView { Text(model.console).font(.system(size: 12, design: .monospaced)).frame(maxWidth: .infinity, alignment: .leading).padding().textSelection(.enabled) }
                    case .setup: setup
                    case .library: library
                    case .reports: reports
                    case .supportReport: supportReport
                    case .advanced: advanced
                    case .system: systemCheck
                    case .security: security
                    case .updates: updates
                    case .about: about
                    case .reset: ResetReview(features:features,blocked:model.running || model.stopping || connection.busy)
                    }
                }.background(themeBackground).foregroundStyle(themeForeground)
                .navigationTitle(selected == .vehicle ? "Vehicle and security details" : title(selected))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { sheet = nil } } }
                .alert("OpenSAAB",isPresented:Binding(get:{features.error != nil || model.error != nil},set:{_ in})) {Button("OK"){features.error=nil;model.error=nil}} message:{Text(features.error ?? model.error ?? "")}
                .alert("Clear DTC", isPresented: $confirmClear) {
                    Button("Cancel", role: .cancel) {}
                    Button("Continue") { Task { await model.shortcut("clear_dtc") } }
                } message: { Text("Open the original Clear DTC menu? The firmware’s own erase confirmation is left for you to answer. This preview has no vehicle connection.") }
            }.presentationDetents(selected == .keypad ? [.medium, .large] : [.large])
        }
        .confirmationDialog(contract.adapter_startup?.select_adapter ?? "", isPresented: Binding(get: {connection.selecting}, set: {if !$0 && connection.selecting {connection.stop()}}), titleVisibility: .visible) {
            Button(contract.adapter_startup?.vlinker_label ?? "") { connection.selectVlinker() }
            Button(contract.adapter_startup?.usb_bridge_label ?? "") { connection.selectUSBBridge() }
            Button(contract.adapter_startup?.cancel ?? "", role: .cancel) { connection.stop() }
        }
        .sheet(isPresented: Binding(get: {connection.transport.selectingDevice}, set: {if !$0 && connection.transport.selectingDevice {connection.stop()}})) { AppleBluetoothPicker(model:connection.transport, onCancel:{connection.stop()}) }
        .onChange(of: scenePhase) { _, phase in if phase != .active { connection.stop(); vlinkerBench.stop() } }
        .onChange(of: connection.setupRequired) { _, needed in if needed {selectFirmware()} }
        .alert("OpenSAAB", isPresented: Binding(get: { model.error != nil && sheet == nil }, set: { _ in })) {
            Button("OK") { model.error = nil }
        } message: { Text(model.error ?? "") }
        .alert("Change diagnostic software?", isPresented: $changeFirmware) {
            Button("Stop and select firmware") { model.stop { sheet = .setup } }
            Button("Keep running", role: .cancel) {}
        } message: { Text("The current connection or emulation must stop before replacing files. Cancelling keeps your current session and selection.") }
        .onChange(of: features.message) { _, value in model.refresh();if !model.running {model.message=value} }
        .alert("Emulation needs review",isPresented:Binding(get:{features.healthReason != nil && sheet == nil && model.error == nil},set:{_ in})) {
            Button("Send report to OpenSAAB") {features.healthReason=nil;features.beginIncidentReport();model.stop{sheet = .supportReport}}
            Button("Keep waiting",role:.cancel){features.healthReason=nil}
        } message:{Text("Emulation stopped unexpectedly, was interrupted, or may be unresponsive. A slow operation or system termination can also cause this warning. Nothing has been uploaded or restarted. Review a report before sending.")}
        .alert(contract.branding.support.title, isPresented: $support) {
            Button(contract.branding.support.donate) { if let url = URL(string: contract.branding.support.url) { openURL(url) } }
            Button(contract.branding.support.community_label) {
                if contract.branding.support.community_url == "https://discord.gg/FxnFe8vQht",
                   let url = URL(string: contract.branding.support.community_url) { openURL(url) }
            }
            Button(contract.branding.support.close, role: .cancel) {}
        } message: { Text(contract.branding.support.message + "\n\n" + contract.branding.support.external + "\n\n" + contract.branding.support.community_message) }
    }
    private var adapterObservation: String {
        let label = connection.vehicle["adapter_label"] as? String ?? ""
        let voltage = connection.vehicle["adapter_voltage"] as? String ?? ""
        return label.isEmpty ? connection.vehicleDescription : [label, voltage].filter { !$0.isEmpty }.joined(separator: " · ")
    }
    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                ProductBrandHeader(subtitle: "\(Bundle.main.object(forInfoDictionaryKey: "OpenSAABFullVersion") as? String ?? "") · 64-bit ARM", compact: true)
                Spacer()
                Button { sheet = .appMenu } label: { Text("⋮") }.buttonStyle(SoftKey()).frame(width: 40)
                    .accessibilityLabel("App menu").accessibilityIdentifier("app-menu")
            }.frame(height: 40)
            Button { sheet = .vehicle } label: { VStack(alignment: .leading, spacing: 2) {
                if connection.hasVehicle {
                    Text(contract.adapter_startup?.identified ?? "").lineLimit(1)
                    Text("VIN: " + connection.vin).font(.system(size: 12, design: .monospaced)).lineLimit(1).accessibilityIdentifier("vehicle-vin")
                    Text(adapterObservation).lineLimit(1).accessibilityIdentifier("vehicle-description")
                } else {
                    Text(connection.busy ? connection.message : model.message).lineLimit(1).accessibilityIdentifier("session-status")
                    Text(model.running ? "Offline emulation · no vehicle connection" : "No vehicle connected · tap for details").lineLimit(1)
                    Text("auth_status: \(features.securityLabel) · \(features.freshness)").lineLimit(1)
                }
            }.font(.system(size: 12)).frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
                .padding(8).background(panel).clipShape(RoundedRectangle(cornerRadius: 8))
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(themeBorder))
            }.buttonStyle(.plain).accessibilityElement(children: .combine)
                .accessibilityIdentifier("session-summary")
            if connection.hasVehicle {
                Text(connection.message).font(.system(size: 12)).frame(maxWidth: .infinity, minHeight: 40, alignment: .leading)
                    .accessibilityIdentifier("connection-status")
            }
            if connection.busy {
                HStack { ProgressView(); Button(contract.adapter_startup?.cancel ?? "") { connection.stop() } }
            }
            if let offer=features.updateOffer, !model.running, let version=offer["version"] as? String {
                Button("Update available · \(version)"){sheet = .updates}.font(.caption)
            }
            if !model.running {
                    Button(contract.labels["connect"] ?? "") { connection.begin(firmwareReady:model.ready) }
                        .buttonStyle(SoftKey(primary:true)).disabled(model.busy || model.stopping || features.busy || connection.busy || vlinkerBench.busy)
                        .accessibilityIdentifier("connect-start")
                    Button((contract.labels["offline"] ?? "")) { model.start() }
                        .buttonStyle(SoftKey()).disabled(!model.ready || model.busy || model.stopping || connection.busy || vlinkerBench.busy)
                        .accessibilityIdentifier("offline-start")
            }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
    private var workspace: some View {
        HStack(alignment: .top, spacing: 8) {
            emulatorColumn
            if showKeypad {
                keypadPanel
            }
        }
    }
    private var emulatorColumn: some View {
        VStack(spacing: 6) {
            GeometryReader { lcdGeo in
                ZStack {
                    Color.black
                    if let frame = model.frame {
                        Image(uiImage: frame).resizable().interpolation(.none).scaledToFit()
                    } else {
                        VStack(spacing: 12) {
                            Text(model.running ? "Loading original firmware…" : "Original Tech 2 menus")
                                .font(.headline)
                            Text(model.ready ? (contract.adapter_startup?.ready ?? "") : "Import your support files and diagnostic image using Firmware selection.")
                                .font(.subheadline).multilineTextAlignment(.center)
                            Text("No firmware is included in this app.").font(.caption).foregroundStyle(.secondary)
                        }.padding()
                    }
                }
                // Keyboard/sheet transitions can propose less space than the
                // fixed controls need. Let SwiftUI fit the display instead of
                // turning a transient negative proposal into an explicit frame.
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Original firmware screen")
                .accessibilityValue(model.screen)
                .accessibilityIdentifier("firmware-screen")
                .contentShape(Rectangle())
                .background(FirmwareKeyboard(active: keyboardActive, send: send))
                .simultaneousGesture(SpatialTapGesture().onEnded { tap in
                    guard model.running, !model.stopping, model.frame != nil,
                          lcdGeo.size.width > 0, lcdGeo.size.height > 0 else { return }
                    let scale = min(lcdGeo.size.width / 320, lcdGeo.size.height / 240)
                    let w = scale * 320, h = scale * 240
                    let x0 = (lcdGeo.size.width - w) / 2, y0 = (lcdGeo.size.height - h) / 2
                    let pt = tap.location
                    if pt.x >= x0, pt.x <= x0 + w, pt.y >= y0 + h * (212.0 / 240.0), pt.y <= y0 + h {
                        let col = min(3, max(0, Int(((pt.x - x0) / w) * 4)))
                        send(["S1", "S2", "S3", "S4"][col])
                    }
                })
                .gesture(LongPressGesture(minimumDuration: 0.5).exclusively(before: DragGesture(minimumDistance: 30))
                    .onEnded { value in
                        switch value {
                        case .first: send("ENTER")
                        case .second(let drag):
                            if abs(drag.translation.height) > abs(drag.translation.width) {
                                if let key = contract.gesture_scrolling.key(swipeUp: drag.translation.height < 0, natural: naturalScrolling) { send(key) }
                            }
                        }
                    })
            }
            HStack(spacing: 6) { ForEach(["S1", "S2", "S3", "S4"], id: \.self) { key($0) } }
            Text("Swipe ↑ / ↓ · Hold for ENTER · Tap softkeys · Esc goes back").font(.system(size: 11)).multilineTextAlignment(.center)
            HStack(spacing: 6) {
                key("EXIT")
                Button((contract.labels["keypad"] ?? "")) { showKeypad.toggle() }.buttonStyle(SoftKey(active: showKeypad)).accessibilityIdentifier("keypad")
                Button((contract.labels["actions"] ?? "")) { sheet = .actions }.buttonStyle(SoftKey()).accessibilityIdentifier("actions")
            }
        }
    }
    private func send(_ name: String) {
        if let code = contract.key_encoders[name] { model.key(code) }
    }
    private func key(_ name: String) -> some View {
        Button(name) { send(name) }.buttonStyle(SoftKey()).disabled(!model.running || model.stopping)
            .accessibilityIdentifier("key-" + name)
    }
    private func keypadButton(label: String, name: String) -> some View {
        Button(label) { send(name) }.buttonStyle(SoftKey(compact: true)).disabled(!model.running || model.stopping)
            .accessibilityIdentifier("key-" + name)
    }
    private static let keypadRows: [[(label: String, key: String)]] = [
        [("HELP", "HELP"), ("↑", "UP"), ("YES", "YES")],
        [("←", "LEFT"), ("ENTER", "ENTER"), ("→", "RIGHT")],
        [("", ""), ("↓", "DOWN"), ("NO", "NO")],
        [("F0", "F0"), ("F1", "F1"), ("F2", "F2")],
        [("F3", "F3"), ("F4", "F4"), ("F5", "F5")],
        [("F6", "F6"), ("F7", "F7"), ("F8", "F8")],
        [("F9", "F9"), ("", ""), ("", "")]
    ]
    private var keypadPanel: some View {
        VStack(alignment: .leading, spacing: 5) {
            HStack {
                Text("KEYPAD").font(.system(size: 11, weight: .bold)).foregroundStyle(.secondary)
                Spacer()
                Button("Done") { showKeypad = false }
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(themeForeground)
                    .accessibilityIdentifier("Done")
            }
            ForEach(0..<Self.keypadRows.count, id: \.self) { r in
                if r == 3 {
                    Rectangle().fill(themeBorder).frame(height: 1).padding(.vertical, 1)
                }
                HStack(spacing: 5) {
                    ForEach(0..<Self.keypadRows[r].count, id: \.self) { c in
                        let item = Self.keypadRows[r][c]
                        if item.key.isEmpty {
                            Color.clear.frame(maxWidth: .infinity, minHeight: 32)
                        } else {
                            keypadButton(label: item.label, name: item.key)
                        }
                    }
                }
            }
        }
        .padding(8)
        .frame(width: 176)
        .background(Color(red: 0.067, green: 0.114, blue: 0.165))
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(themeBorder))
    }
    private var keypad: some View {
        ScrollView {
            VStack(spacing: 8) {
                Text("Arrows move one item. ENTER selects. EXIT returns within the firmware.").font(.caption)
                ForEach(0..<Self.keypadRows.count, id: \.self) { r in
                    HStack(spacing: 8) {
                        ForEach(0..<Self.keypadRows[r].count, id: \.self) { c in
                            let item = Self.keypadRows[r][c]
                            if item.key.isEmpty { Color.clear.frame(maxWidth: .infinity, minHeight: 32) }
                            else { keypadButton(label: item.label, name: item.key) }
                        }
                    }
                }
            }.padding()
        }
    }
    private func link<V:View>(_ label:String,to content:V) -> some View {
        NavigationLink {content.navigationTitle(label).navigationBarTitleDisplayMode(.inline).toolbar {ToolbarItem(placement:.confirmationAction){Button("Done"){sheet=nil}}}
            .alert("OpenSAAB", isPresented: Binding(get: {features.error != nil || model.error != nil}, set: {_ in})) {
                Button("OK") {features.error=nil;model.error=nil}
            } message: {Text(features.error ?? model.error ?? "")}
        } label:{Text(label)}.buttonStyle(SoftKey())
    }
    private var actions: some View {
        ScrollView { VStack(spacing: 10) {
            ForEach(contract.menus.actions) { row in actionRow(row) }
            Text("No vehicle connected. Original menus and saved reports work offline. Diagnostic shortcuts need an identified vehicle and supported adapter; these are not included in this preview.").font(.caption)
        }.padding() }
    }
    @ViewBuilder private func actionRow(_ row: ProductContract.MenuRow) -> some View {
        switch row.id {
        case "saved_reports": link(row.label, to: reports)
        case "vehicle_details": link(row.label, to: vehicleDetails.task { await features.refresh() })
        case "app_menu": link(row.label, to: appMenu)
        case "expand": Button(expanded ? (contract.labels["restore"] ?? "") : row.label) { expanded.toggle(); sheet = nil }.buttonStyle(SoftKey())
        case "original_menus": Button(row.label) { model.cancelShortcut(); sheet = nil }.buttonStyle(SoftKey())
        case "clear_dtc": Button(row.label) { confirmClear = true }.buttonStyle(SoftKey())
        case "security_access", "ecu_info", "read_dtc", "engine_data":
            Button(row.label) { Task { await model.shortcut(row.id) } }.buttonStyle(SoftKey())
        case "engine_codes": Button(row.label) { model.error = "Read engine codes — HS-CAN requires a supported adapter and a fresh vehicle identity. This adapter-free preview cannot read or clear vehicle codes." }.buttonStyle(SoftKey())
        default: EmptyView()
        }
    }
    private var appMenu: some View {
        ScrollView { VStack(spacing: 10) {
            if VlinkerBenchModel.transportAvailable { Button("HS-CAN ECM probe") { sheet = .hscan }.buttonStyle(SoftKey()).disabled(model.running || model.stopping || features.busy || connection.busy || vlinkerBench.busy) }
            ForEach(contract.menus.app) { row in appMenuRow(row) }
        }.padding() }
    }
    @ViewBuilder private func appMenuRow(_ row: ProductContract.MenuRow) -> some View {
        switch row.id {
        case "stop": if model.running || connection.busy { Button(connection.busy ? (contract.adapter_startup?.cancel ?? "") : row.label) { model.stop(); sheet = nil }.buttonStyle(SoftKey()).disabled(model.stopping).accessibilityIdentifier("stop-or-start") }
        case "offline": if !model.running { Button(row.label) { model.start(); sheet = nil }.buttonStyle(SoftKey()).disabled(model.stopping || features.busy || connection.busy || vlinkerBench.busy || !model.ready).accessibilityIdentifier("stop-or-start") }
        case "firmware": Button(row.label) { selectAfterDismiss = true; sheet = nil }.buttonStyle(SoftKey())
        case "library": link(row.label, to: library).disabled(model.running || model.stopping || connection.busy)
        case "preferences": link(row.label, to: preferences)
        case "advanced": link(row.label, to: advanced)
        case "report": link(row.label, to: supportReport)
        case "console": link(row.label, to: ScrollView { Text(model.console).font(.system(size: 12, design: .monospaced)).padding().textSelection(.enabled) })
        case "updates": link(row.label, to: updates)
        case "about": link(row.label, to: about)
        case "help": link(row.label, to: controlsHelp)
        default: EmptyView()
        }
    }
    private var controlsHelp: some View { ScrollView { VStack(alignment: .leading, spacing: 16) {
        Text("Swipe up or down on the Tech 2 screen to move one item. Hold the screen for ENTER. S1–S4 follow the firmware labels. EXIT returns within the firmware; it does not stop emulation. Open Keypad for arrows, numbers and other keys.")
        Text("Change swipe direction in App menu → Preferences → Natural scrolling.")
        Text("Keyboard: arrows navigate, Return or keypad Enter selects, and Escape goes back. Close dialogs to return keyboard control to the firmware.")
        Text("Choose Original menus to cancel automatic navigation and take control. Clear DTC always asks for confirmation; the original firmware’s erase prompt remains for you to answer.")
    }.padding() } }
    private var preferences: some View { ScrollView { VStack(alignment: .leading, spacing: 16) {
        Text("Firmware display").font(.headline)
        Toggle(contract.gesture_scrolling.label, isOn: $naturalScrolling)
            .accessibilityIdentifier("natural-scrolling")
        Text(naturalScrolling ? contract.gesture_scrolling.natural_description : contract.gesture_scrolling.directional_description)
            .font(.subheadline).accessibilityIdentifier("scroll-direction-description")
        Text("Applies to swipes on the Tech 2 screen. Arrow keys and scrolling elsewhere in the app stay the same. Your choice is saved on this device.")
            .font(.caption).foregroundStyle(.secondary)
    }.padding() } }
    private func selectFirmware() {
        if model.running || connection.busy { changeFirmware = true } else { sheet = .setup }
    }
    private var setup: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("Import your existing Tech 2 support files and diagnostic software.").font(.headline)
                Text("Use files you are entitled to use. This preview includes no Vetronix software or diagnostic image. Choose a diagnostic language and software version below, or import a permitted ZIP/BIN. Support components are imported separately; nothing is bundled.")
                    .font(.subheadline)
                Text(model.setupStatus).font(.subheadline).accessibilityIdentifier("setup-status")
                Text("Diagnostic language").font(.headline)
                Picker("Diagnostic language",selection:Binding(get:{features.selectedLanguage},set:{features.selectLanguage($0)})){
                    ForEach(features.languages,id: \.0){code,name in Text(name).tag(code)}
                }.pickerStyle(.menu).disabled(features.busy)
                Picker("Software version",selection:$features.selection){ForEach(features.choices){image in Text(image.label).tag(image.id)}}.pickerStyle(.menu).disabled(features.busy)
                Text("Only catalogued diagnostic languages are offered. The native app interface is English; selecting a card language does not translate the app.").font(.caption)
                Button("Download and continue"){Task{if await model.downloadFirmware() { sheet = nil }}}.buttonStyle(SoftKey(primary:true)).disabled(model.busy || features.busy || model.running || model.stopping)
                    .accessibilityIdentifier("download-firmware")
                Text("Downloads require internet and use the same pinned archive and image checksums as Android. Use software you are entitled to use.").font(.caption)
                if features.busy {ProgressView("Downloading / verifying…");Button("Cancel"){features.cancel()}.buttonStyle(SoftKey())}
                Text(features.message).font(.caption)
                Text("Selected: " + features.activeLabel).font(.subheadline)
                ForEach(EmulatorModel.components) { item in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(item.title).font(.subheadline)
                        Button((model.present.contains(item.id) ? "Replace " : "Import ") + item.id) {
                            component = item.id; importing = true
                        }.buttonStyle(SoftKey()).disabled(model.busy || features.busy || model.running || model.stopping)
                        if model.present.contains(item.id) { Text("Imported").font(.caption).foregroundStyle(.green) }
                    }
                }
                if model.busy { ProgressView("Checking and importing…") }
                if model.ready {
                    Button("Continue") { sheet = nil }.buttonStyle(SoftKey(primary:true))
                        .disabled(model.busy || features.busy).accessibilityIdentifier("setup-continue")
                }
                Text("Support files are checked against the Android profile. ZIP/BIN card imports require one 32 MiB Tech 2 image. Originals stay in the firmware library; changing the working card saves a verified backup. Invalid or cancelled setup preserves the selected software.").font(.caption).foregroundStyle(.secondary)
                Text("Keep your own backup. Updating the app preserves imported files; deleting the app removes its local files.").font(.caption)
            }.padding()
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data], allowsMultipleSelection: false) { result in
            switch result {
            case .success(let urls): if let url = urls.first { model.importFile(url, as: component) }
            case .failure(let error): model.error = error.localizedDescription
            }
        }
        .alert("OpenSAAB", isPresented: Binding(get: { model.error != nil }, set: { _ in })) {
            Button("OK") { model.error = nil }
        } message: { Text(model.error ?? "") }
    }
    private func title(_ selected:Sheet)->String {
        switch selected {case .hscan:return "HS-CAN ECM probe";case .appMenu:return "App menu";case .help:return "Firmware controls";case .reset:return "Review security reset";case .setup:return "Firmware selection";case .keypad:return "Firmware keypad";case .library:return "Firmware library";case .reports:return "Saved DTC reports";case .supportReport:return "Report issue";case .advanced:return "Adv. Features";case .system:return "System Check";case .security:return "Security status";case .updates:return "OpenSAAB updates";case .about:return "About OpenSAAB";default:return selected.rawValue.capitalized}
    }
    private var library:some View {
        List {Text("Current software: " + features.activeLabel)
            ForEach(features.library){image in Button(image.label){Task{await features.activate(image)}}.disabled(model.running || connection.busy || features.busy)}
            Text("Immutable originals and working-card backups stay on this device. Selection preserves saved working data when the same image is already active.").font(.caption)
        }.task{await features.refresh()}
    }
    private var security:some View {ScrollView{VStack(alignment:.leading,spacing:16){Text("auth_status: " + features.securityLabel + " · " + features.freshness).font(.headline);Text(features.securityDetails);Text("Processing and fresh collection are unavailable in this adapter-free build. No service request is sent from this screen.").font(.caption)}.padding()}}
    private var vehicleDetails: some View { ScrollView { VStack(alignment: .leading, spacing: 12) {
        if connection.hasVehicle {
            Text("VIN: " + connection.vin).font(.system(.headline, design: .monospaced))
            Text(connection.vehicleDescription)
            Text(adapterObservation)
            ForEach(["gearbox", "body"], id: \.self) { key in
                if let value = connection.vehicle[key] as? String, !value.isEmpty { Text(value) }
            }
            if let observed = connection.vehicle["observed_utc"] as? String { Text("Observed connection · " + observed).font(.caption) }
            Text(connection.message).font(.caption)
        } else { Text("No current vehicle identity. Connect to read a fresh VIN.") }
        Text("auth_status: " + features.securityLabel + " · " + features.freshness)
        Text(features.securityDetails).font(.caption)
    }.padding() } }
    private var advanced: some View { ScrollView { VStack(spacing: 12) {
        ForEach(contract.menus.advanced) { row in
            switch row.id {
            case "system": link(row.label, to: systemCheck)
            case "password": link(row.label, to: passwordPreference)
            case "reset": link(row.label, to: ResetReview(features: features, blocked: model.running || model.stopping)).disabled(model.running || model.stopping || features.busy)
            case "adapters": link(row.label, to: VlinkerBenchView(model: vlinkerBench, blocked: model.running || model.stopping || features.busy || connection.busy))
            case "usb_tests": Button(row.label) { model.error = "USB tests are excluded from this iOS preview. No hardware command was sent." }.buttonStyle(SoftKey())
            default: EmptyView()
            }
        }
    }.padding() } }
    private var passwordPreference: some View { ScrollView { VStack(alignment: .leading, spacing: 12) {
        Text("Security Access Password").font(.headline)
        SecureField("Case-sensitive service password", text: $password).textContentType(.password).textInputAutocapitalization(.never).autocorrectionDisabled()
        Toggle("Remember on this device (Keychain)", isOn: $rememberPassword)
        Button("Save password preference") { features.savePassword(rememberPassword ? password : ""); password = "" }.buttonStyle(SoftKey())
        Text(features.passwordMessage).font(.caption)
        Text("The password is not sent anywhere here. Processing requires matching collection evidence and vehicle identity; no live security job is available in this adapter-free build.").font(.caption)
    }.padding() } }

    private var systemCheck:some View {ScrollView{VStack(alignment:.leading,spacing:12){
        Text("OpenSAAB " + ProductModel.version + " · build " + String(ProductModel.build)).font(.headline)
        Text("iOS " + UIDevice.current.systemVersion + " · " + ProductModel.deviceModel + " · arm64")
        Text("RAM: " + ByteCountFormatter.string(fromByteCount:Int64(ProcessInfo.processInfo.physicalMemory),countStyle:.memory))
        Text("Imported support components: " + String(model.present.count) + "/4")
        Text(model.ready ? "Offline emulation inputs present. Component signatures and checksums are revalidated at startup." : "Import missing support components in Firmware selection.")
        Text("No hardware connection is attempted. This check does not qualify a device for vehicle diagnostics or establish firmware redistribution rights.").font(.caption)
    }.padding()}}
    private var reports:some View {ScrollView{VStack(alignment:.leading,spacing:12){
        if features.reports.isEmpty{Text("No saved DTC reports. Completed HS-CAN ECM reads and captured original firmware code lists appear here. Saved observations do not establish a current vehicle connection.")}
        ForEach(features.reports,id:\.self){id in Button(features.reportTitles[id] ?? id){Task{await features.readReport(id)}}.accessibilityIdentifier("saved-dtc-report-row").buttonStyle(SoftKey())}
        if !features.reportText.isEmpty{Text(features.reportText).accessibilityIdentifier("saved-dtc-report-text").font(.system(size:12,design:.monospaced)).textSelection(.enabled);ShareLink(item:features.reportText){Text("Export / share report")} }
        Text("List coverage is not a complete vehicle scan. Sharing is explicit and may include a captured VIN. Review before sharing.").font(.caption)
    }.padding()}.task{await features.listReports()}}
    private var supportReport:some View {
        ScrollView { VStack(alignment:.leading,spacing:12) {
            Text("OpenSAAB " + ProductModel.version + " · build " + String(ProductModel.build)).font(.caption).foregroundStyle(.secondary)
            Text("Tell us the exact steps, what happened and what you expected. Reports can document success, too.").font(.headline)
            Picker("Testing context",selection:$features.testingContext){ForEach(["Not specified","In a vehicle","On a bench","Without an adapter"],id:\.self){Text($0)}}
            TextEditor(text:$features.supportDescription).focused($reportEditing).frame(minHeight:120).overlay(RoundedRectangle(cornerRadius:8).stroke(themeBorder)).accessibilityIdentifier("report-description")
            TextField("Optional email or forum handle",text:$features.contact).textInputAutocapitalization(.never).autocorrectionDisabled()
            Toggle("Include this contact for follow-up",isOn:$features.contactConsent)
            Text("Stored privately for the project operator until an administrator deletes it. No email app or account is needed. Raw logs, VINs, CAN/security data, credentials, firmware and screenshots are excluded. Your description is included as reviewed; avoid private codes. Nothing uploads automatically.").font(.caption)
            if !ProductModel.reportUploadEnabled {Text("Uploading is disabled in this app build. You can prepare, restore and export reports locally.").font(.caption)}
            if !features.reviewedReport.isEmpty {
                Text(features.receipt.isEmpty ? "Review exactly what will be sent" : "Reviewed report (already sent)").font(.headline)
                Text(features.reviewedReport).font(.system(size:11,design:.monospaced)).textSelection(.enabled).accessibilityIdentifier("support-report-preview")
                ShareLink(item:features.reviewedReport){Text("Save / share reviewed JSON")}
            }
        }.padding() }
        .safeAreaInset(edge:.bottom,spacing:0) {
            VStack(alignment:.leading,spacing:8) {
                if reportEditing { Button("Hide keyboard") { hideReportKeyboard() }.font(.caption) }
                if !features.reviewedReport.isEmpty && features.receipt.isEmpty {
                    Toggle("I reviewed this report and agree to private upload",isOn:$features.uploadConsent).font(.caption)
                }
                HStack(spacing:8) {
                    Button("Prepare report"){hideReportKeyboard();Task{await features.prepareReport()}}.buttonStyle(SoftKey()).disabled(features.busy)
                    Button("Send to OpenSAAB"){hideReportKeyboard();Task{await features.uploadReport()}}.buttonStyle(SoftKey(primary:true)).disabled(!features.canSendReviewedReport).accessibilityIdentifier("send-support-report")
                }
                if features.reviewedReport.isEmpty {Text("Prepare and review the report before sending.").font(.caption)}
                else if features.receipt.isEmpty && !features.uploadConsent {Text("Review the JSON above, then confirm private upload.").font(.caption)}
                if features.busy{HStack{ProgressView();Button("Cancel"){features.cancel()}}}
                if !features.supportMessage.isEmpty {Text(features.supportMessage).font(.caption).accessibilityIdentifier("support-result")}
            }.padding(12).frame(maxWidth:.infinity).background(themeBackground)
            .overlay(alignment:.top){Rectangle().fill(themeBorder).frame(height:1)}
        }
        .onDisappear { features.uploadConsent = false }
    }
    private func hideReportKeyboard() {
        reportEditing = false
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),to:nil,from:nil,for:nil)
    }
    private var updates:some View {ScrollView{VStack(alignment:.leading,spacing:12){
        Text("Installed: " + ProductModel.version + " · build " + String(ProductModel.build) + " · iOS arm64").font(.headline)
        Toggle("Check for updates automatically while idle",isOn:$features.automaticUpdates).onChange(of:features.automaticUpdates){_,value in UserDefaults.standard.set(value,forKey:"automaticUpdates")}
        Text("At most once per day while foreground and idle. No vehicle or device identifiers are sent. No automatic download, installation or diagnostic interruption.").font(.caption)
        Button("Check now"){Task{await features.checkUpdates()}}.buttonStyle(SoftKey()).disabled(model.running || features.busy)
        Text(features.updateMessage)
        if let offer=features.updateOffer,let url=offer["url"] as? String,let target=URL(string:url){Button("View update"){openURL(target)}.buttonStyle(SoftKey());Button("Remind me tomorrow"){features.remindTomorrow()}.buttonStyle(SoftKey())}
    }.padding()}}
    private var about:some View {ScrollView{VStack(alignment:.leading,spacing:14){
        ApprovedLogo().frame(height:100)
        Text("OpenSAAB T2 · " + ProductModel.version).font(.title2)
        Text("Original Tech 2 diagnostic menus · iOS arm64 preview")
        Text("The Xcode Debug simulator can identify a vehicle through vLinker using this Mac’s Bluetooth. Direct iPhone BLE is implemented but awaits physical adapter qualification. Full vLinker firmware diagnostics remain unavailable. This build contains no firmware. No App Store or TestFlight qualification is claimed.")
        Link("OpenSAAB website",destination:URL(string:"https://www.opensaab.com/")!)
        Link("Community & support",destination:URL(string:"https://www.opensaab.com/static/t2/community.html")!)
        if contract.branding.support.community_url == "https://discord.gg/FxnFe8vQht",
           let url = URL(string: contract.branding.support.community_url) {
            Link(contract.branding.support.community_label,destination:url)
        }
        Link("Private iOS source",destination:URL(string:"https://github.com/djfremen/OpenSAAB-iOS")!)
        Text("Acknowledgments: Matthias Claesson (TrionicCAN_flasher), Bojer, roffe84, rogue33 and tpw_rules for their earlier community work, mentorship and advice. They are not claimed as contributors to this repository.").font(.caption)
        Text("Source retains MPL-2.0 and dependency notices. Original diagnostic firmware has separate licensing terms. OpenSAAB is independent and not affiliated with SAAB, GM, Bosch, Vetronix or adapter manufacturers.").font(.caption)
    }.padding()}}

}

private struct ResetReview: View {
    @ObservedObject var features: ProductModel
    let blocked: Bool
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        ScrollView {VStack(alignment:.leading,spacing:16) {
            Text("Clear offset · fresh security data").font(.headline)
            Text("Remove saved VIN, security code and seed/key data from this emulator’s working card. A verified backup is saved. Clear BEFORE fresh collection, never after processing. This does not clear DTCs or reset access in a vehicle. This build cannot collect fresh vehicle data.")
            Button("Clear security data",role:.destructive){Task{await features.resetSecurity();if features.error == nil {dismiss()}}}.buttonStyle(SoftKey()).disabled(blocked || features.busy)
            Button("Cancel"){dismiss()}.buttonStyle(SoftKey())
            if features.busy {ProgressView("Backing up and verifying…")}
        }.padding()}
    }
}
