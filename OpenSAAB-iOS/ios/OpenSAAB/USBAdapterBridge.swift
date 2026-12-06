// SPDX-License-Identifier: MPL-2.0
import Foundation
import Network

// Thin simulator network binding. The M4's canonical Rust Nano driver owns USB,
// framing, a single fresh request, ISO-TP flow control and channel teardown.
@MainActor final class USBAdapterBridge {
    private let root: URL
    private var link: NWConnection?
    private var incoming = Data()
    private var completion: (([String:Any])->Void)?
    private var attempt = ""
    private var submitted = false
    private var timeout: Timer?
    init(root: URL) { self.root = root }
    var available: Bool { configuration != nil }
    private var configuration: [String:Any]? {
        #if DEBUG && targetEnvironment(simulator)
        guard let data = try? Data(contentsOf: root.appendingPathComponent("usb-bridge.json")), data.count < 1024,
              let v = try? JSONSerialization.jsonObject(with:data) as? [String:Any],
              v["schema"] as? Int == 1, v["host"] as? String == "127.0.0.1",
              v["port"] as? Int == 8768, v["adapter"] as? String == "vcx_nano",
              let token = v["token"] as? String, token.count == 32,
              token.utf8.allSatisfy({ (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0) }) else { return nil }
        return v
        #else
        return nil
        #endif
    }
    func start(attempt: String, completion: @escaping ([String:Any])->Void) {
        guard link == nil else { return }
        self.attempt=attempt; self.completion=completion; incoming=Data(); submitted=false
        guard let config=configuration else { finish(["status":"failed","usb_closed":true,"error":"USB bridge configuration unavailable"]); return }
        let connection=NWConnection(host:"127.0.0.1",port:8768,using:.tcp);link=connection
        timeout=Timer.scheduledTimer(withTimeInterval:44,repeats:false) { [weak self] _ in
            Task { @MainActor in self?.stop() }
        }
        connection.stateUpdateHandler={ [weak self, weak connection] state in
            MainActor.assumeIsolated {
                guard let self, self.link === connection else { return }
                switch state {
                case .ready:
                    self.submitted=true
                    self.send(["schema":1,"op":"read_vin","adapter":"vcx_nano","attempt_id":attempt,"token":config["token"]!])
                    self.receive()
                case .failed(let error): self.fail(error.localizedDescription)
                default: break
                }
            }
        }
        connection.start(queue:.main)
    }
    private func send(_ value:[String:Any]) {
        guard let connection=link, let data=try? JSONSerialization.data(withJSONObject:value),data.count<4096 else { fail("Bridge request unavailable");return }
        connection.send(content:data+Data([10]),completion:.contentProcessed { [weak self, weak connection] error in
            MainActor.assumeIsolated { if let self,self.link === connection, let error { self.fail(error.localizedDescription) } }
        })
    }
    private func receive() {
        guard let connection=link else { return }
        connection.receive(minimumIncompleteLength:1,maximumLength:8192) { [weak self, weak connection] bytes,_,closed,error in
            MainActor.assumeIsolated {
                guard let self,self.link === connection else { return }
                if let bytes {
                    self.incoming.append(bytes)
                    guard self.incoming.count<=65536 else { self.fail("Bridge response exceeded limit");return }
                    while let end=self.incoming.firstIndex(of:10) {
                        let line=Data(self.incoming[..<end]);self.incoming.removeSubrange(...end)
                        guard let value=try? JSONSerialization.jsonObject(with:line) as? [String:Any],value["schema"] as? Int == 1 else { self.fail("Invalid bridge response");return }
                        if value["type"] as? String == "result" {
                            guard value["attempt_id"] as? String == self.attempt, let report=value["report"] as? [String:Any] else { self.fail("Bridge attempt identity mismatch");return }
                            self.finish(report);return
                        }
                        guard value["type"] as? String == "started", value["adapter"] as? String == "vcx_nano" else { self.fail("Unexpected bridge response");return }
                    }
                }
                if let error { self.fail(error.localizedDescription) }
                else if closed { self.fail("Bridge disconnected before USB release confirmation") }
                else { self.receive() }
            }
        }
    }
    func stop() {
        guard link != nil else { return }
        if submitted { send(["schema":1,"op":"cancel","attempt_id":attempt]) }
        else { finish(["status":"failed","usb_closed":true,"error":"Connection cancelled before USB request"]) }
    }
    private func fail(_ error:String) { finish(["status":"failed","usb_closed":!submitted,"error":error]) }
    private func finish(_ input:[String:Any]) {
        var report=input;if report["attempt_id"] == nil { report["attempt_id"]=attempt }
        // Save private observations, never reload them as a current connection.
        let folder=root.appendingPathComponent("usb-bridge-tests").appendingPathComponent(attempt)
        try? FileManager.default.createDirectory(at:folder,withIntermediateDirectories:true)
        if let data=try? JSONSerialization.data(withJSONObject:report,options:[.prettyPrinted,.sortedKeys]) { try? data.write(to:folder.appendingPathComponent("result.json"),options:.atomic) }
        timeout?.invalidate();timeout=nil
        link?.stateUpdateHandler=nil;link?.cancel();link=nil
        let callback=completion;completion=nil;callback?(report)
    }
}
