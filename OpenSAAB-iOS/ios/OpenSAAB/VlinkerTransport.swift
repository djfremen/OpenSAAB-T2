// SPDX-License-Identifier: MPL-2.0
import Foundation
import Network
import CoreBluetooth

@MainActor protocol VlinkerLink: AnyObject {
    var kind: String { get }
    func open(_ packet: @escaping ([String: Any]) -> Void)
    func send(_ request: [String: Any])
    func shutdown()
}

// Simulator OS binding. All protocol decisions remain in the shared core.
@MainActor final class MacVlinkerLink: VlinkerLink {
    let kind = "simulator-mac-bluetooth-relay"
    private var connection: NWConnection?
    private var incoming = Data()
    private var packet: (([String: Any]) -> Void)?
    func open(_ packet: @escaping ([String: Any]) -> Void) {
        self.packet = packet
        let link = NWConnection(host: "127.0.0.1", port: 8767, using: .tcp); connection = link
        link.stateUpdateHandler = { [weak self, weak link] state in
            MainActor.assumeIsolated {
                guard let self, self.connection === link else { return }
                switch state {
                case .ready: self.send(["op":"open", "schema":1]); self.receive()
                case .failed(let error): self.failed("Mac Bluetooth connection unavailable: " + error.localizedDescription)
                default: break
                }
            }
        }
        link.start(queue: .main)
    }
    func send(_ request: [String: Any]) {
        guard let link = connection, let bytes = try? JSONSerialization.data(withJSONObject:request), bytes.count < 4096 else { failed("Transport request unavailable"); return }
        link.send(content:bytes + Data([10]), completion:.contentProcessed { [weak self, weak link] error in
            MainActor.assumeIsolated { if let self, self.connection === link, let error { self.failed("Transport write failed: " + error.localizedDescription) } }
        })
    }
    private func receive() {
        guard let link = connection else { return }
        link.receive(minimumIncompleteLength:1, maximumLength:8192) { [weak self, weak link] data, _, complete, error in
            MainActor.assumeIsolated {
                guard let self, self.connection === link else { return }
                if let data {
                    self.incoming.append(data)
                    guard self.incoming.count <= 65536 else { self.failed("Transport response exceeded limit"); return }
                    while let newline = self.incoming.firstIndex(of:10) {
                        let line = self.incoming[..<newline]; self.incoming.removeSubrange(...newline)
                        guard let value = try? JSONSerialization.jsonObject(with:Data(line)) as? [String:Any] else { self.failed("Invalid transport response"); return }
                        self.packet?(value)
                        if self.connection !== link { return }
                    }
                }
                if let error { self.failed("Transport disconnected: " + error.localizedDescription) }
                else if complete { self.failed("Transport closed before Bluetooth release confirmation") }
                else { self.receive() }
            }
        }
    }
    private func failed(_ message: String) { packet?(["type":"closed", "error":message, "bluetooth_closed":false]) }
    func shutdown() { connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil; packet = nil }
}

// Physical iPhone binding to the Apple transport also compiled into the Mac app.
@MainActor final class PhoneVlinkerLink: VlinkerLink {
    let kind = "iphone-direct-ble"
    private let transport = AppleBLETransport(allowed: { command in
        command.withCString { opensaab_vlinker_allowed($0) } == 1
    })
    func open(_ packet: @escaping ([String:Any])->Void) {
        transport.open { value in MainActor.assumeIsolated { packet(value) } }
    }
    func send(_ request: [String:Any]) { transport.send(request) }
    func shutdown() { transport.shutdown() }
}
