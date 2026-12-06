// SPDX-License-Identifier: MPL-2.0
import SwiftUI
import UniformTypeIdentifiers

struct FirmwareComponent: Identifiable {
    let id: String
    let title: String
}
struct EmulatorSnapshot: Decodable {
    let instructions: UInt64
    let welcome_ms: UInt64?
    let screen: String
    let failure: String?
}

// All core calls and the handle lifetime are confined to this serial queue.
final class NativeEngine {
    private let queue = DispatchQueue(label: "com.opensaab.ios.emulator", qos: .userInitiated)
    private var handle: OpaquePointer?
    private var timer: DispatchSourceTimer?
    private var paused = false
    private var observationTime = DispatchTime.now()
    private var rgba = [UInt8](repeating: 0, count: 320 * 240 * 4)

    func start(directory: URL, output: URL, receive: @escaping (Data?, EmulatorSnapshot?, String?) -> Void) {
        queue.async { [self] in
            _ = self.close()
            var error = [CChar](repeating: 0, count: 1024)
            self.handle = directory.path.withCString { folder in
                output.path.withCString { session in
                    opensaab_create_offline(folder, session, &error, error.count)
                }
            }
            guard self.handle != nil else {
                let message = String(cString: error)
                DispatchQueue.main.async { receive(nil, nil, message) }
                return
            }
            self.paused = false
            let timer = DispatchSource.makeTimerSource(queue: self.queue)
            timer.schedule(deadline: .now(), repeating: .milliseconds(40))
            timer.setEventHandler { [weak self] in
                guard let self, !self.paused, let handle = self.handle else { return }
                let result = opensaab_advance(handle, 25)
                if DispatchTime.now().uptimeNanoseconds - self.observationTime.uptimeNanoseconds >= 1_000_000_000 { _ = opensaab_observe(handle); self.observationTime = .now() }
                var snapshot: EmulatorSnapshot?
                if let raw = opensaab_snapshot(handle) {
                    defer { opensaab_free_string(raw) }
                    let data = Data(String(cString: raw).utf8)
                    snapshot = try? JSONDecoder().decode(EmulatorSnapshot.self, from: data)
                }
                let frameOK = opensaab_copy_rgba(handle, &self.rgba, self.rgba.count) == 0
                let pixels = frameOK ? Data(self.rgba) : nil
                let captured = snapshot
                let failure = captured?.failure ?? (result == 0 && frameOK ? nil : "Emulation stopped. See Console for the last state.")
                var finalFailure = failure
                if failure != nil, let saveError = self.close() {finalFailure = (failure ?? "Session ended") + " · " + saveError}
                DispatchQueue.main.async { receive(pixels, captured, finalFailure) }
            }
            self.timer = timer
            timer.resume()
        }
    }
    func key(_ code: UInt8) {
        queue.async { if let handle = self.handle { _ = opensaab_key(handle, code) } }
    }
    func pause(_ value: Bool) { queue.async { self.paused = value } }
    func stop(completion: @escaping (String?) -> Void) {
        queue.async { let error = self.close(); DispatchQueue.main.async {completion(error)} }
    }
    private func close() -> String? {
        timer?.setEventHandler {}; timer?.cancel(); timer = nil
        var failure: String?
        if let handle {
            var buffer = [CChar](repeating:0,count:1024)
            if opensaab_finish(handle,&buffer,buffer.count) != 0 {failure = String(cString:buffer)}
            opensaab_destroy(handle)
        }
        handle = nil
        return failure
    }
}

@MainActor
final class EmulatorModel: ObservableObject {
    static let components = [
        FirmwareComponent(id: "eprom.bin", title: "EPROM support file"),
        FirmwareComponent(id: "opsys.dwn", title: "Operating-system support file"),
        FirmwareComponent(id: "candi.bin", title: "CANdi support file"),
        FirmwareComponent(id: "card.bin", title: "Diagnostic software image")
    ]
    @Published var present: Set<String> = []
    @Published var running = false
    @Published var stopping = false
    @Published var frame: UIImage?
    @Published var screen = ""
    @Published var message = "Import your files to get started."
    @Published var console = "iOS offline preview. No adapter or vehicle connection.\n"
    @Published var error: String?
    @Published var busy = false
    @Published var showSetup = false
    let firmware: URL
    let product: ProductModel
    let connection: VehicleConnectionModel
    private var lastPixels: Data?
    private let engine = NativeEngine()
    private var generation = UUID()
    private var lastScreen = ""
    var ready: Bool { present.count == Self.components.count }
    var missingComponents: [String] { Self.components.filter { !present.contains($0.id) }.map(\.id) }
    var setupStatus: String {
        if ready { return "Ready · Run without an adapter" }
        let prefix = present.contains("card.bin") ? "Diagnostic image selected. Still needed: " : "Still needed: "
        return prefix + missingComponents.joined(separator: ", ")
    }

    init(root: URL? = nil) {
        let documents = root ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        product = ProductModel(root: documents)
        connection = VehicleConnectionModel(root: documents)
        firmware = documents.appendingPathComponent("firmware", isDirectory: true)
        try? FileManager.default.createDirectory(at: firmware, withIntermediateDirectories: true)
        refresh()
    }
    func refresh() {
        present = Set(Self.components.filter { FileManager.default.fileExists(atPath: firmware.appendingPathComponent($0.id).path) }.map(\.id))
        if ready { message = "Ready · Run without an adapter" }
    }
    func downloadFirmware() async -> Bool {
        guard !running, !stopping, !busy, !product.busy, !connection.busy else { return false }
        let installed = await product.download()
        refresh()
        if installed { message = setupStatus }
        return installed && ready
    }
    func importFile(_ url: URL, as component: String) {
        guard !running, !stopping, !busy, !product.busy, !connection.busy else { return }
        busy=true
        Task {
            let access=url.startAccessingSecurityScopedResource()
            defer{if access{url.stopAccessingSecurityScopedResource()};busy=false}
            do{try await product.install(url,component:component);refresh();message=product.message}
            catch{self.error=error.localizedDescription}
        }
    }
    func start() {
        guard ready, !running, !stopping, !busy, !product.busy, !connection.busy else { return }
        connection.clear()
        generation = UUID(); let token = generation
        running = true; frame = nil; screen = ""; lastScreen = "";lastPixels=nil
        message = "Starting original firmware · Offline"
        log("Started offline emulation; no vehicle connected.")
        let output = firmware.deletingLastPathComponent().appendingPathComponent("runs/" + token.uuidString)
        product.sessionBegan(run: output)
        engine.start(directory: firmware, output: output) { [weak self] pixels, snapshot, failure in
            guard let self, self.generation == token, self.running else { return }
            if let snapshot {
                self.screen = snapshot.screen
                if snapshot.screen != self.lastScreen {
                    self.lastScreen = snapshot.screen
                    self.log(snapshot.screen.split(separator: "\n").map(String.init).joined(separator: " | "))
                }
                if let ms = snapshot.welcome_ms { self.message = "Original firmware active · Offline · Startup \(String(format: "%.1f", Double(ms)/1000))s" }
            }
            if let pixels { let changed=self.lastPixels != pixels;self.product.receivedFrame(changed:changed);if changed{self.frame=Self.image(pixels);self.lastPixels=pixels} }
            if let failure {
                self.log(failure); self.running = false; self.frame = nil
                self.message = "Session ended · Offline"; self.product.sessionEnded(expected:false); self.error = failure
            }
        }
    }
    func stop(then completion: (() -> Void)? = nil) {
        if connection.busy { connection.stop { self.stop(then: completion) }; return }
        connection.stop()
        guard running, !stopping else { completion?(); return }
        stopping = true; generation = UUID()
        engine.stop { saveError in
            self.running = false; self.stopping = false; self.frame = nil; self.screen = ""
            self.product.sessionEnded(expected:saveError == nil);
            if let saveError {self.error=saveError;self.log(saveError)}; self.lastPixels=nil
            self.message = "Emulation stopped · No vehicle connection"; self.log("Stopped normally.")
            completion?()
        }
    }
    func cancelShortcut() { log("Original menus selected · manual control.") }
    func shortcut(_ action: String) async {
        let target = action == "security_access" ? "security" : action
        do {
            // Offline sessions never inherit a VIN from history. The shared Android
            // navigator rejects missing identity and sends no key; adapter binding
            // and live execution remain a separate, excluded qualification.
            let result = try await ProductCore.async(root: product.root, op: "navigation", fields: ["target": target, "vin": "", "full_control": false])
            guard result["active"] as? Bool != true, result["key"] == nil || result["key"] is NSNull else {
                throw ProductFailure(message: "Offline session unexpectedly offered vehicle navigation")
            }
            error = "This preview has no adapter or identified vehicle. Use the original menus to explore offline. " + "Diagnostic shortcuts require a supported vehicle connection."
        } catch { self.error = error.localizedDescription }
    }
    func key(_ code: UInt8) { if running && !stopping { product.input();engine.key(code) } }
    func sceneActive(_ value: Bool) { if !value {connection.stop()}; engine.pause(!value);product.sceneActive(value) }
    func log(_ line: String) {
        guard !line.isEmpty else { return }
        console += line + "\n"
        if console.count > 24_000 { console = String(console.suffix(20_000)) }
    }
    private static func image(_ pixels: Data) -> UIImage? {
        guard let provider = CGDataProvider(data: pixels as CFData), let cg = CGImage(width: 320, height: 240,
            bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: 1280, space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.last.rawValue), provider: provider,
            decode: nil, shouldInterpolate: false, intent: .defaultIntent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
