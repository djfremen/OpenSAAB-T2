// SPDX-License-Identifier: MPL-2.0
import Foundation
import Network
import SwiftUI

// Native binding only: command sequence, framing, validation and deadlines live in Rust.
enum VlinkerCore {
    static func event(_ handle: OpaquePointer, _ value: [String: Any]) throws -> [String: Any] {
        let input = String(decoding: try JSONSerialization.data(withJSONObject: value), as: UTF8.self)
        guard let raw = input.withCString({ opensaab_vlinker_event(handle, $0) }) else {
            throw ProductFailure(message: "vLinker workflow unavailable")
        }
        defer { opensaab_vlinker_free_string(raw) }
        guard let response = try JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String: Any] else {
            throw ProductFailure(message: "Invalid workflow response")
        }
        return response
    }
}

@MainActor final class VlinkerBenchModel: ObservableObject {
    @Published var status = "No Bluetooth session started."
    @Published var busy = false
    @Published var vin = ""
    @Published var identity = ""
    @Published var trace = ""
    @Published var savedTest = ""
    @Published var probeDisplay = ""
    @Published var selectingDevice = false
    @Published var devices: [[String:String]] = []
    @Published var scanning = false
    private var probeMode = ""
    static var simulatorRelayAvailable: Bool {
        #if DEBUG && targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }
    private var handle: OpaquePointer?
    private var link: VlinkerLink?
    private let linkFactory: () -> VlinkerLink
    init(linkFactory: (() -> VlinkerLink)? = nil) {
        self.linkFactory = linkFactory ?? {
            #if targetEnvironment(simulator)
            return MacVlinkerLink()
            #else
            return PhoneVlinkerLink()
            #endif
        }
    }
    static var transportAvailable: Bool {
        #if targetEnvironment(simulator)
        return simulatorRelayAvailable
        #else
        return true
        #endif
    }
    private var timer: Timer?, closeTimer: Timer?
    private var pending: [String: Any]?
    private var profile: [String: Any] = [:]
    private var readVIN = false, closing = false
    private var runID = ""
    private var requestsAttempted = 0, requestsWritten = 0
    private var commandAttempts: [String: Int] = [:]
    private var commandWrites: [String: Int] = [:]
    private var completion: (([String: Any]) -> Void)?

    func start(readVIN: Bool, startup: Bool = false, probe: String = "", owner: String = "", completion: (([String: Any]) -> Void)? = nil) {
        guard !busy, Self.transportAvailable else { return }
        self.readVIN = readVIN
        self.probeMode = probe
        probeDisplay = ""
        self.completion = completion
        busy = true; closing = false; pending = nil; profile = [:]
        vin = ""; identity = ""; trace = ""; savedTest = ""
        requestsAttempted = 0; requestsWritten = 0; commandAttempts = [:]; commandWrites = [:]; runID = UUID().uuidString
        status = readVIN ? "Connecting for a fresh ECM VIN read…" : "Connecting to identify the adapter…"
        handle = probe.isEmpty ? (startup ? opensaab_vlinker_create_startup() : opensaab_vlinker_create(readVIN ? 1 : 0)) : opensaab_vlinker_create_probe(probe == "ecm_dtc" ? 1 : 0)
        record("start", ["mode": probe.isEmpty ? (readVIN ? "bench_ecm_vin" : "adapter_identity") : probe])
        guard let handle else { fail("vLinker workflow unavailable", closeConfirmed:true); return }
        var claim: [String:Any] = ["op":"claim"]
        if !owner.isEmpty { claim["owner"] = owner }
        guard let acquired = try? VlinkerCore.event(handle, claim), acquired["state"] as? String == "idle" else {
            fail("Finish the active workflow before connecting", closeConfirmed:true); return
        }
        let transport = linkFactory(); link = transport; let token = runID
        devices = []; selectingDevice = transport.kind == "iphone-direct-ble"; scanning = selectingDevice
        timer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.core(["op": "tick"]) }
        }
        transport.open { [weak self] value in
            guard let self, self.busy, self.runID == token else { return }
            self.message(value)
        }
    }
    private func record(_ event: String, _ fields: [String: Any] = [:]) {
        var row = fields; row["event"] = event; row["utc"] = ISO8601DateFormatter().string(from: Date())
        if let data = try? JSONSerialization.data(withJSONObject: row, options: [.sortedKeys]), trace.utf8.count + data.count < 128 * 1024 {
            trace += String(decoding: data, as: UTF8.self) + "\n"
        }
    }
    private func send(_ value: [String:Any]) { link?.send(value) }
    private func message(_ value: [String: Any]) {
        record("relay", value)
        switch value["type"] as? String {
        case "candidates": devices = value["devices"] as? [[String:String]] ?? []
        case "scanning": scanning = value["scanning"] as? Bool ?? false
        case "selected": selectingDevice = false; scanning = false; status = "Connecting to selected Bluetooth adapter…"
        case "ready":
            guard !closing else { return }
            let mcBLE = AppleBLEProfile.accepts(value)
            var macSPP = false
            #if DEBUG && targetEnvironment(simulator)
            macSPP = link?.kind == "simulator-mac-bluetooth-relay" && value["transport"] as? String == "macos-classic-spp" && value["uuid"] as? String == "00001101-0000-1000-8000-00805f9b34fb" && value["device_name"] as? String == "Carista EVO"
            #endif
            guard mcBLE || macSPP else {
                pending = ["state":"failed", "error":"Unsupported Bluetooth transport profile"]; close(); return
            }
            profile = value
            status = "Connected to selected Bluetooth adapter."
            core(["op": "start"])
        case "rx": if !closing { core(["op": "rx", "bytes": value["bytes"] ?? []]) }
        case "write_completed":
            if let command = value["command"] as? String { commandWrites[command, default: 0] += 1 }
            if value["command"] as? String == "021A900000000000" { requestsWritten += 1 }
        case "error": core(["op": "error", "message": value["message"] ?? "Bluetooth transport failed"])
        case "closed":
            let error = value["error"] as? String ?? ""
            if !error.isEmpty { pending = ["state": "failed", "error": error] }
            finish(closeConfirmed: value["bluetooth_closed"] as? Bool ?? error.isEmpty)
        default: break
        }
    }
    private func core(_ event: [String: Any]) {
        guard let handle, busy, !closing else { return }
        do {
            let value = try VlinkerCore.event(handle, event)
            if let completed = value["completed"] as? [String: Any] { record("prompt_complete", completed) }
            switch value["state"] as? String {
            case "send":
                guard let command = value["command"] as? String else { throw ProductFailure(message: "Missing workflow command") }
                commandAttempts[command, default: 0] += 1
                if command == "021A900000000000" { requestsAttempted += 1 }
                status = command == "021A900000000000" ? "Reading a fresh ECM VIN…" : "Adapter command: " + command
                record("write_attempt", ["command": command])
                send(["op": "write", "command": command])
            case "complete", "failed": pending = value; close()
            default: break
            }
        } catch { pending = ["state": "failed", "error": error.localizedDescription]; close() }
    }
    func selectDevice(_ id: String) {
        guard busy, !closing, selectingDevice, devices.contains(where: {$0["id"] == id}) else { return }
        send(["op":"select", "id":id])
    }
    func findDevices() { guard busy, !closing, selectingDevice else { return }; send(["op":"scan"]) }
    func stop() {
        guard busy, !closing else { return }
        core(["op": "cancel", "message": "Bluetooth test cancelled; no automatic replay"])
    }
    private func close() {
        guard !closing else { return }
        closing = true; selectingDevice = false; scanning = false; timer?.invalidate(); timer = nil
        status = "Closing Bluetooth test…"
        closeTimer = Timer.scheduledTimer(withTimeInterval: 5, repeats: false) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.busy else { return }
                if self.link?.kind == "iphone-direct-ble" { self.status = "Waiting for Bluetooth disconnect confirmation…" }
                else { self.fail("Bluetooth release was not confirmed", closeConfirmed:false) }
            }
        }
        send(["op":"close"])
    }
    private func fail(_ message: String, closeConfirmed: Bool) {
        guard busy else { return }
        pending = ["state": "failed", "error": message]; finish(closeConfirmed: closeConfirmed)
    }
    private func finish(closeConfirmed: Bool) {
        guard busy else { return }
        timer?.invalidate(); closeTimer?.invalidate(); timer = nil; closeTimer = nil
        let transportKind = link?.kind ?? "unopened"
        link?.shutdown(); link = nil
        if let handle { opensaab_vlinker_destroy(handle) }; handle = nil
        let success = pending?["state"] as? String == "complete" && closeConfirmed
        let result = success ? pending?["result"] as? [String: Any] ?? [:] : [:]
        vin = result["vin"] as? String ?? ""
        probeDisplay = probeMode.isEmpty ? "" : result["display"] as? String ?? ""
        identity = [result["product"], result["chip_firmware"], result["voltage"]].compactMap { $0 as? String }.joined(separator: " · ")
        status = success ? (vin.isEmpty ? "Identified: " + identity : "ECM VIN: " + vin) : pending?["error"] as? String ?? "Bluetooth test failed"
        record("finished", ["success": success, "bluetooth_closed": closeConfirmed])
        let report: [String: Any] = ["schema": 1, "status": success ? (readVIN ? "vin_received" : "identified") : "failed",
            "observed_utc": ISO8601DateFormatter().string(from: Date()), "transport": transportKind,
            "probe_mode": probeMode, "app_version": ProductModel.version, "app_build": ProductModel.build, "result": result,
            "ble_profile": profile, "transport_profile": profile, "message": status, "bluetooth_closed": closeConfirmed,
            "command_attempts": commandAttempts, "command_writes": commandWrites, "host_vehicle_request_attempts": requestsAttempted, "host_vehicle_requests_written": requestsWritten,
            "firmware_emulation": false, "automatic_replay": false]
        do {
            let root = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
                .appendingPathComponent("vlinker-tests/" + runID, isDirectory: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try JSONSerialization.data(withJSONObject: report, options: [.prettyPrinted, .sortedKeys]).write(to: root.appendingPathComponent("result.json"), options: .atomic)
            try Data(trace.utf8).write(to: root.appendingPathComponent("transcript.jsonl"), options: .atomic)
            savedTest = "Saved test: " + runID
            if success && !probeMode.isEmpty {
                var request = report; request["op"] = "save"; request["schema"] = 1; request["app_build"] = String(ProductModel.build)
                request["root"] = root.deletingLastPathComponent().deletingLastPathComponent().path
                let input = String(decoding:try JSONSerialization.data(withJSONObject:request), as:UTF8.self)
                guard let raw = input.withCString({opensaab_hscan_report_json($0)}) else { throw ProductFailure(message:"Diagnostic report could not be saved") }
                defer { opensaab_vlinker_free_string(raw) }
                let saved = try JSONSerialization.jsonObject(with:Data(String(cString:raw).utf8)) as? [String:Any] ?? [:]
                if let error = saved["error"] as? String { throw ProductFailure(message:error) }
                savedTest = "Report saved · Open Saved DTC reports to review or share."
            }
        } catch { savedTest = "Test log could not be saved: " + error.localizedDescription }
        busy = false; closing = false
        let callback = completion; completion = nil
        callback?(report)
    }
}

struct VlinkerBenchView: View {
    @ObservedObject var model: VlinkerBenchModel
    let blocked: Bool
    var hscanOnly = false
    var onReports: (() -> Void)? = nil
    @Environment(\.scenePhase) private var scenePhase
    private var labels: [String: String] { ProductContract.current.vlinker_bench_test ?? [:] }
    var body: some View {
        ScrollView { VStack(alignment: .leading, spacing: 12) {
            ProductBrandHeader(subtitle: hscanOnly ? "HS-CAN ECM probe" : labels["title"] ?? "")
            if !hscanOnly { Text("Power the bench ECM and adapter. Close other diagnostic apps. Identify checks the adapter only. Read ECM VIN sends one read request on P-bus (500 kbit/s, pins 6/14).")
                .font(.caption) }
            if blocked { Text("Stop emulation before starting a Bluetooth test.").font(.caption) }
            if !hscanOnly { HStack {
                Button(labels["identify"] ?? "") { model.start(readVIN: false) }.buttonStyle(SoftKey())
                    .accessibilityIdentifier("vlinker-identify")
                Button(labels["read_vin"] ?? "") { model.start(readVIN: true) }.buttonStyle(SoftKey(primary: true))
                    .accessibilityIdentifier("vlinker-read-vin")
            }.disabled(blocked || model.busy || !VlinkerBenchModel.transportAvailable || labels.isEmpty) }
            Text("ECM-only reads · 500 kbit/s · fresh VIN per probe. Software identifiers are separate from adapter firmware. Codes retain raw status and are not cleared.").font(.caption)
            VStack(spacing: 8) {
                Button(labels["read_ecm_info"] ?? "Read ECM information — HS-CAN") { model.start(readVIN: true, probe: "ecm_info") }
                    .buttonStyle(SoftKey(primary: true)).accessibilityIdentifier("hscan-read-info")
                Button(labels["read_ecm_codes"] ?? "Read engine codes — HS-CAN") { model.start(readVIN: true, probe: "ecm_dtc") }
                    .buttonStyle(SoftKey()).accessibilityIdentifier("hscan-read-codes")
            }.disabled(blocked || model.busy || !VlinkerBenchModel.transportAvailable)
            Button(labels["stop"] ?? "") { model.stop() }.buttonStyle(SoftKey()).disabled(!model.busy)
            Text(model.probeDisplay.isEmpty ? model.status : "Read complete · Adapter connection closed").accessibilityIdentifier("vlinker-status")
            if model.probeDisplay.isEmpty && !model.identity.isEmpty { Text(model.identity).font(.caption) }
            if model.probeDisplay.isEmpty && !model.vin.isEmpty { Text(model.vin).font(.system(.title3, design: .monospaced)).textSelection(.enabled).accessibilityIdentifier("vlinker-vin") }
            if !model.probeDisplay.isEmpty { ScrollView { Text(model.probeDisplay).font(.system(size: 12, design: .monospaced)).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled).accessibilityIdentifier("hscan-result") }.frame(maxHeight: 320) }
            Text(model.savedTest).font(.caption).accessibilityIdentifier("hscan-saved-report")
            if let onReports {
                Button("Saved DTC reports", action: onReports).buttonStyle(SoftKey()).disabled(model.busy).accessibilityIdentifier("hscan-saved-reports")
            }

            DisclosureGroup(ProductContract.current.labels["console"] ?? "") {
                Text(VlinkerBenchModel.simulatorRelayAvailable ? "Development transport: this M4’s Bluetooth helper. Direct physical iPhone BLE requires separate qualification." : "Direct iPhone BLE transport. This implementation still requires physical adapter qualification.").font(.caption)

                ScrollView { Text(model.trace).font(.system(size: 10, design: .monospaced)).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled) }
                    .frame(maxHeight: 220)
            }
            Spacer(minLength: 0)
        }.padding() }.modifier(ProductSurface()).onDisappear { model.stop() }
            .sheet(isPresented: Binding(get: {model.selectingDevice}, set: {if !$0 && model.selectingDevice {model.stop()}})) { AppleBluetoothPicker(model:model) }
            .onChange(of: scenePhase) { _, phase in if phase != .active { model.stop() } }
    }
}

struct AppleBluetoothPicker: View {
    @ObservedObject var model: VlinkerBenchModel
    var onCancel: (() -> Void)? = nil
    var body: some View {
        NavigationStack {
            List {
                Text("Power the adapter and close other diagnostic apps. Choose the device you intend to read.")
                ForEach(model.devices, id: \.self) { device in
                    Button { if let id = device["id"] {model.selectDevice(id)} } label: {
                        VStack(alignment:.leading) { Text(device["name"] ?? "Bluetooth adapter"); Text(device["id"] ?? "").font(.caption) }
                    }.accessibilityIdentifier("bluetooth-device-" + (device["id"] ?? ""))
                }
                if model.devices.isEmpty { Text(model.scanning ? "Scanning for Carista EVO / vLinker MC-IOS…" : "No supported BLE adapter found.") }
                Button("Find nearby adapters") {model.findDevices()}.disabled(model.scanning)
            }.navigationTitle("Select Bluetooth adapter")
                .toolbar { ToolbarItem(placement:.cancellationAction) { Button("Cancel") {if let onCancel {onCancel()} else {model.stop()}} } }
        }.interactiveDismissDisabled(model.busy)
    }
}
