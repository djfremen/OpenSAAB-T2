// SPDX-License-Identifier: MPL-2.0
import Foundation
import Combine

// Native UI, Bluetooth, network and HTTPS effects only. Startup decisions live in shared Rust.
@MainActor final class VehicleConnectionModel: ObservableObject {
    @Published var busy = false
    @Published var selecting = false
    @Published var setupRequired = false
    @Published var state = "idle"
    @Published var message = ""
    @Published var vehicle: [String: Any] = [:]
    @Published var vehicleDescription = ""
    @Published var attemptID = ""
    private let root: URL
    let transport = VlinkerBenchModel()
    private let usbBridge: USBAdapterBridge
    private var selectedAdapter = "bluetooth_mic"
    private var transportObserver: AnyCancellable?
    private var handle: OpaquePointer?
    private var generation = UUID()
    private var timer: Timer?
    private var request: BoundedHTTPS?
    private var stopCompletions: [() -> Void] = []
    var vin: String { vehicle["vin"] as? String ?? "" }
    var hasVehicle: Bool { !vin.isEmpty }
    init(root: URL) {
        self.root = root
        usbBridge = USBAdapterBridge(root:root)
        transportObserver = transport.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }
    }
    func begin(firmwareReady: Bool) {
        guard !busy, !transport.busy else { return }
        clear()
        generation = UUID()
        handle = root.path.withCString { opensaab_connection_create($0) }
        timer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
            Task { @MainActor in if self?.busy == true { self?.event(["op":"tick"]) } }
        }
        event(["op":"begin", "firmware_ready":firmwareReady])
    }
    func selectUSBBridge() {
        selectedAdapter = "vcx_nano_bridge"
        event(["op":"select_adapter", "adapter":selectedAdapter, "transport_available":usbBridge.available])
    }
    func selectVlinker() {
        selectedAdapter = "bluetooth_mic"
        event(["op":"select_adapter", "adapter":"bluetooth_mic", "transport_available":VlinkerBenchModel.transportAvailable])
    }
    func stop(then completion: (() -> Void)? = nil) {
        if let completion { stopCompletions.append(completion) }
        if handle != nil { event(["op":"cancel"]); return }
        vehicle = [:]; vehicleDescription = ""
        request?.cancel(); request = nil
        transport.stop(); usbBridge.stop()
        finishOwnership()
    }
    private func finishOwnership() {
        generation = UUID()
        timer?.invalidate(); timer = nil
        request?.cancel(); request = nil
        if let handle { opensaab_connection_destroy(handle) }; handle = nil
        let callbacks = stopCompletions; stopCompletions = []
        callbacks.forEach { $0() }
    }
    func clear() {
        guard !busy, !transport.busy else { return }
        stop()
        state = "idle"; message = ""; vehicle = [:]; vehicleDescription = ""; attemptID = ""
        busy = false; selecting = false; setupRequired = false
    }
    private func event(_ value: [String: Any]) {
        guard let handle else { return }
        do {
            let input = String(decoding: try JSONSerialization.data(withJSONObject: value), as: UTF8.self)
            guard let raw = input.withCString({ opensaab_connection_event(handle, $0) }) else { throw ProductFailure(message:"Connection workflow unavailable") }
            defer { opensaab_free_string(raw) }
            guard let result = try JSONSerialization.jsonObject(with: Data(String(cString: raw).utf8)) as? [String: Any] else { throw ProductFailure(message:"Invalid connection workflow result") }
            apply(result)
        } catch {
            // The shared coordinator retains ownership until the transport callback confirms cleanup.
            let cancelled = "{\"op\":\"cancel\"}".withCString { opensaab_connection_event(handle, $0) }
            if let cancelled {
                defer { opensaab_free_string(cancelled) }
                if let value = try? JSONSerialization.jsonObject(with: Data(String(cString:cancelled).utf8)) as? [String:Any] { apply(value) }
            }
            vehicle = [:]; message = error.localizedDescription
            request?.cancel(); transport.stop(); usbBridge.stop()
        }
    }
    private func apply(_ value: [String: Any]) {
        state = value["state"] as? String ?? "failed"
        busy = value["busy"] as? Bool ?? false
        selecting = state == "selecting"
        setupRequired = state == "setup_required"
        message = value["message"] as? String ?? ""
        vehicle = value["vehicle"] as? [String: Any] ?? [:]
        vehicleDescription = value["description"] as? String ?? ""
        attemptID = value["attempt_id"] as? String ?? ""
        if !busy { timer?.invalidate(); timer = nil }
        switch value["effect"] as? String {
        case "discover_vin":
            let token = generation
            if selectedAdapter == "vcx_nano_bridge" {
                usbBridge.start(attempt:attemptID) { [weak self] report in
                    guard let self,self.generation == token,self.busy else { return }
                    if self.state == "stopping" { self.event(["op":"transport_closed","usb_closed":report["usb_closed"] as? Bool ?? false]) }
                    else { self.event(["op":"probe_result","report":report]) }
                }
                break
            }
            transport.start(readVIN: true, startup: true, owner: attemptID) { [weak self] report in
                guard let self, self.generation == token, self.busy else { return }
                if self.state == "stopping" {
                    self.event(["op":"transport_closed", "bluetooth_closed":report["bluetooth_closed"] as? Bool ?? false])
                } else { self.event(["op":"probe_result", "report":report]) }
            }
        case "lookup":
            guard let address = value["url"] as? String, let url = URL(string:address),
                  let limit = value["maximum_bytes"] as? Int, let timeout = value["timeout_seconds"] as? Double else {
                event(["op":"lookup_unavailable"]); return
            }
            var input = URLRequest(url:url); input.setValue("application/json",forHTTPHeaderField:"Accept")
            let client = BoundedHTTPS(); request = client; let token = generation
            client.run(input, limit:limit, resourceTimeout:timeout, requestTimeout:7) { [weak self] result in
                Task { @MainActor in
                    guard let self, self.generation == token, self.busy else { return }
                    self.request = nil
                    switch result {
                    case .success(let (bytes,status)):
                        self.event(["op":"lookup_result", "http_status":status, "body":String(data:bytes,encoding:.utf8) ?? ""])
                    case .failure: self.event(["op":"lookup_unavailable"])
                    }
                }
            }
        case "cancel_transport": request?.cancel(); request = nil; transport.stop(); usbBridge.stop()
        default: break
        }
        if !busy { finishOwnership() }
    }
}
