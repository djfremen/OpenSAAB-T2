// SPDX-License-Identifier: MPL-2.0
import XCTest
@testable import OpenSAAB

final class CaptureProtocol: URLProtocol {
    static var received = 0
    override class func canInit(with request: URLRequest) -> Bool {true}
    override class func canonicalRequest(for request: URLRequest) -> URLRequest {request}
    override func startLoading() {
        Self.received += 1
        if request.url!.path == "/hang" {return}
        let size = ["/oversize","/chunked"].contains(request.url!.path) ? 128 : 4
        let response = HTTPURLResponse(url:request.url!,statusCode:200,httpVersion:"HTTP/1.1",headerFields:request.url!.path == "/chunked" ? [:] : ["Content-Length":String(size)])!
        client?.urlProtocol(self,didReceive:response,cacheStoragePolicy:.notAllowed)
        client?.urlProtocol(self,didLoad:Data(repeating:65,count:size))
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}
@MainActor final class FixtureVlinkerLink: VlinkerLink {
    var kind = "synthetic-fixture"
    var opened = 0
    var sent: [[String:Any]] = []
    var receiver: (([String:Any])->Void)?
    var onSend: (([String:Any])->Void)?
    func open(_ packet: @escaping ([String:Any])->Void) { opened += 1; receiver = packet }
    func send(_ value: [String:Any]) { sent.append(value); onSend?(value) }
    func shutdown() {}
    func emit(_ value: [String:Any]) { receiver?(value) }
}
final class ProductTests: XCTestCase {
    func testAppleBLEDiscoveryDistinguishesNamesWithoutTreatingUUIDAsModel() {
        XCTAssertEqual(AppleBLEProfile.advertised("Carista EVO"), .evo)
        XCTAssertEqual(AppleBLEProfile.advertised("vLinker MC-IOS"), .mc)
        XCTAssertNil(AppleBLEProfile.advertised("vLinker FD"))
        XCTAssertNil(AppleBLEProfile.advertised("Carista OBD"))
        XCTAssertEqual(AppleBLEProfile.evo.service, AppleBLEProfile.mc.service)
        XCTAssertTrue(AppleBLEProfile.accepts(["service":"18F0","write":"2AF1","notify":"2AF0","write_type":"withResponse"]))
        XCTAssertFalse(AppleBLEProfile.accepts(["service":"FFF0","write":"FFF2","notify":"FFF1","write_type":"withResponse"]))
        XCTAssertFalse(AppleBLEProfile.accepts(["service":"18F0","write":"2AF1","notify":"2AF0","write_type":"withoutResponse"]))
    }
    @MainActor func testPhonePickerRequiresExplicitDiscoveredDeviceAndCancelsBeforeCommands() {
        let link=FixtureVlinkerLink();link.kind="iphone-direct-ble"
        let model=VlinkerBenchModel(linkFactory:{link})
        model.start(readVIN:true)
        XCTAssertTrue(model.selectingDevice)
        link.emit(["type":"candidates", "devices":[["id":"evo-one","name":"Carista EVO","transport":"ble"],["id":"mc-two","name":"vLinker MC-IOS","transport":"ble"]]])
        XCTAssertEqual(model.devices.count,2)
        XCTAssertFalse(link.sent.contains{$0["op"] as? String == "write"})
        model.selectDevice("unknown")
        XCTAssertFalse(link.sent.contains{$0["op"] as? String == "select"})
        model.selectDevice("evo-one")
        XCTAssertEqual(link.sent.last?["id"] as? String,"evo-one")
        XCTAssertFalse(link.sent.contains{$0["op"] as? String == "write"})
        model.stop();link.emit(["type":"closed","bluetooth_closed":true])
        XCTAssertFalse(model.busy);XCTAssertFalse(model.selectingDevice);XCTAssertTrue(model.vin.isEmpty)
        XCTAssertEqual(opensaab_vlinker_busy(),0)
    }
    @MainActor func testPhoneEvoKnownGATTProfileUsesSharedProductIdentityAndFreshVIN() {
        let link=FixtureVlinkerLink();link.kind="iphone-direct-ble"
        let model=VlinkerBenchModel(linkFactory:{link})
        link.onSend={ [weak link] value in
            guard let link else {return}
            if value["op"] as? String == "close" {link.emit(["type":"closed","bluetooth_closed":true]);return}
            guard let command=value["command"] as? String else {return}
            link.emit(["type":"write_completed","command":command])
            let reply:String
            switch command {
            case "ATZ":reply="ELM327"
            case "VTI":reply="Carista EVO v2.2.84"
            case "VTVERS":reply="MIC3413 V2.0.84"
            case "ATRV":reply="12.0V"
            case "VTPRON":reply="6 [AT]"
            case "VTPBRD":reply="500000"
            case "021A900000000000":reply="7E8 10 13 5A 90 59 53 33 46\r7E8 21 44 34 39 59 58 34 31\r7E8 22 30 30 30 30 30 31 00"
            default:reply="OK"
            }
            link.emit(["type":"rx","bytes":Array((reply+"\r>").utf8)])
        }
        model.start(readVIN:true)
        link.emit(["type":"selected","id":"evo-one"])
        link.emit(["type":"ready","transport":"ble","device_name":"Carista EVO","service":"18F0","write":"2AF1","notify":"2AF0","write_type":"withResponse"])
        XCTAssertFalse(model.busy);XCTAssertEqual(model.vin,"YS3FD49YX41000001")
        XCTAssertTrue(model.identity.contains("Carista EVO"))
        XCTAssertEqual(link.sent.filter{$0["command"] as? String == "021A900000000000"}.count,1)
        XCTAssertEqual(link.sent.filter{$0["command"] as? String == "VTPC"}.count,1)
        XCTAssertEqual(opensaab_vlinker_busy(),0)
    }

    @MainActor func testProbeNativeOwnershipStopReleaseAndLateCallbacks() {
        let first = FixtureVlinkerLink(), second = FixtureVlinkerLink()
        let a = VlinkerBenchModel(linkFactory:{first}), b = VlinkerBenchModel(linkFactory:{second})
        a.start(readVIN:true, probe:"ecm_dtc")
        XCTAssertTrue(a.busy); XCTAssertEqual(first.opened,1)
        b.start(readVIN:true, probe:"ecm_info")
        XCTAssertFalse(b.busy); XCTAssertEqual(second.opened,0)
        XCTAssertTrue(b.status.contains("active workflow"))
        a.stop(); XCTAssertTrue(a.busy); XCTAssertEqual(opensaab_vlinker_busy(),1)
        first.emit(["type":"closed", "bluetooth_closed":true])
        XCTAssertFalse(a.busy); XCTAssertEqual(opensaab_vlinker_busy(),0)
        XCTAssertTrue(a.vin.isEmpty); XCTAssertTrue(a.probeDisplay.isEmpty)
        first.emit(["type":"rx", "bytes":Array("late VIN>".utf8)])
        XCTAssertTrue(a.vin.isEmpty)
        b.start(readVIN:true, probe:"ecm_info")
        XCTAssertEqual(second.opened,1); XCTAssertTrue(b.busy)
        b.stop(); second.emit(["type":"closed", "bluetooth_closed":true])
        XCTAssertEqual(opensaab_vlinker_busy(),0)
    }
    @MainActor func testProbeNativeTimeoutAndDisconnectNeverPublishPartialCodes() async throws {
        for timeout in [true,false] {
            let link=FixtureVlinkerLink(), model=VlinkerBenchModel(linkFactory:{link})
            link.onSend = { [weak link] event in
                guard let link else {return}
                if event["op"] as? String == "close" {link.emit(["type":"closed","bluetooth_closed":true]);return}
                guard let command=event["command"] as? String else {return}
                link.emit(["type":"write_completed","command":command])
                if command == "03A9811200000000" {return}
                let reply: String
                switch command {
                case "ATZ":reply="ELM327"
                case "VTI":reply="vLinker MC+ fixture"
                case "VTVERS":reply="MIC3313 V2.0.92"
                case "ATRV":reply="12.0V"
                case "VTPRON":reply="6 [AT]"
                case "VTPBRD":reply="500000"
                case "021A900000000000":reply="7E8 10 13 5A 90 59 53 33 46\r7E8 21 44 34 39 59 58 34 31\r7E8 22 30 30 30 30 30 31 00"
                case "0210020000000000":reply="7E8 01 50 00 00 00 00 00 00"
                case "0120000000000000":reply="7E8 01 60 00 00 00 00 00 00"
                default:reply="OK"
                }
                link.emit(["type":"rx","bytes":Array((reply+"\r>").utf8)])
            }
            model.start(readVIN:true, probe:"ecm_dtc")
            link.emit(["type":"ready","service":"18F0","write":"2AF1","notify":"2AF0","write_type":"withResponse"])
            XCTAssertTrue(model.busy)
            if timeout {
                let deadline=Date().addingTimeInterval(6)
                while model.busy && Date()<deadline {try await Task.sleep(nanoseconds:100_000_000)}
                XCTAssertEqual(link.sent.filter{$0["command"] as? String == "0120000000000000"}.count,1)
                XCTAssertEqual(link.sent.filter{$0["command"] as? String == "VTPC"}.count,1)
            } else {link.emit(["type":"closed","error":"Synthetic Bluetooth disconnect","bluetooth_closed":true])}
            XCTAssertFalse(model.busy);XCTAssertTrue(model.vin.isEmpty);XCTAssertTrue(model.probeDisplay.isEmpty)
            XCTAssertEqual(link.sent.filter{$0["command"] as? String == "03A9811200000000"}.count,1)
            XCTAssertEqual(opensaab_vlinker_busy(),0)
        }
    }
    @MainActor func testProbeRejectsWrongBLEProfileBeforeAnyAdapterCommand() {
        let link=FixtureVlinkerLink(), model=VlinkerBenchModel(linkFactory:{link})
        model.start(readVIN:true, probe:"ecm_dtc")
        link.emit(["type":"ready","service":"FFFF","write":"2AF1","notify":"2AF0","write_type":"withResponse"])
        XCTAssertFalse(link.sent.contains { $0["op"] as? String == "write" })
        XCTAssertTrue(model.busy)
        link.emit(["type":"closed","bluetooth_closed":true])
        XCTAssertFalse(model.busy); XCTAssertTrue(model.status.contains("Unsupported")); XCTAssertTrue(model.vin.isEmpty)
    }
    @MainActor func testMacSppProfileRequiresSimulatorBindingAndSPPUUID() {
        #if DEBUG && targetEnvironment(simulator)
        for (kind, uuid, accepted) in [("simulator-mac-bluetooth-relay", "00001101-0000-1000-8000-00805f9b34fb", true),
                                     ("iphone-direct-ble", "00001101-0000-1000-8000-00805f9b34fb", false),
                                     ("simulator-mac-bluetooth-relay", "FFFF", false)] {
            let link = FixtureVlinkerLink(); link.kind = kind
            let model = VlinkerBenchModel(linkFactory: { link })
            model.start(readVIN: true)
            link.emit(["type":"ready", "transport":"macos-classic-spp", "uuid":uuid, "device_name":"Carista EVO"])
            XCTAssertEqual(link.sent.filter { $0["command"] as? String == "ATZ" }.count, accepted ? 1 : 0)
            if accepted { model.stop() }
            link.emit(["type":"closed", "bluetooth_closed":true])
            XCTAssertFalse(model.busy); XCTAssertTrue(model.vin.isEmpty)
            XCTAssertFalse(link.sent.contains { $0["command"] as? String == "021A900000000000" })
        }
        #endif
    }
    func testChipsoftStartupOwnershipRejectsOverlapAndLateVINAfterCancel() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let handle = try XCTUnwrap(root.path.withCString { opensaab_connection_create($0) })
        defer { opensaab_connection_destroy(handle) }
        func event(_ value: [String:Any]) throws -> [String:Any] {
            let input = String(decoding:try JSONSerialization.data(withJSONObject:value),as:UTF8.self)
            let raw = try XCTUnwrap(input.withCString { opensaab_connection_event(handle,$0) })
            defer { opensaab_free_string(raw) }
            return try XCTUnwrap(JSONSerialization.jsonObject(with:Data(String(cString:raw).utf8)) as? [String:Any])
        }
        XCTAssertEqual(try event(["op":"begin","firmware_ready":true])["effect"] as? String,"select_adapter")
        XCTAssertEqual(try event(["op":"select_adapter","adapter":"vlinker_mc_plus","transport_available":true])["effect"] as? String,"discover_vin")
        XCTAssertEqual(try event(["op":"cancel"])["state"] as? String,"stopping")
        XCTAssertThrowsError(try ProductCore.call(root:root,op:"install",fields:[:]), "Saved-file changes wait for confirmed adapter release") {
            XCTAssertTrue($0.localizedDescription.contains("Stop the active connection or emulation"))
        }
        XCTAssertEqual(try event(["op":"probe_result","report":["status":"vin_received"]])["state"] as? String,"stopping")
        XCTAssertEqual(try event(["op":"transport_closed","bluetooth_closed":true])["state"] as? String,"cancelled")
        XCTAssertThrowsError(try ProductCore.call(root:root,op:"install",fields:[:])) {
            XCTAssertTrue($0.localizedDescription.contains("Missing import"), "Released startup no longer blocks file handling")
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath:root.appendingPathComponent("last-vehicle.json").path))
    }
    @MainActor
    func testNormalConnectionPickerCancelDoesNotReuseHistory() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        defer { try? FileManager.default.removeItem(at:root) }
        try Data("{\"vin\":\"YS3FD49YX41000001\"}".utf8).write(to:root.appendingPathComponent("last-vehicle.json"))
        let model = VehicleConnectionModel(root:root)
        XCTAssertFalse(model.hasVehicle)
        model.begin(firmwareReady:true)
        XCTAssertTrue(model.selecting)
        model.stop()
        XCTAssertFalse(model.busy)
        XCTAssertFalse(model.hasVehicle)
        model.begin(firmwareReady:false)
        XCTAssertTrue(model.setupRequired)
        XCTAssertFalse(model.hasVehicle)
        model.clear()
    }
    func testVlinkerSharedWorkflowRejectsWrongAdapterAndLateReplies() throws {
        let handle = try XCTUnwrap(opensaab_vlinker_create(1))
        defer { opensaab_vlinker_destroy(handle) }
        XCTAssertEqual(try VlinkerCore.event(handle, ["op":"start"])["command"] as? String, "ATZ")
        func response(_ text: String) throws -> [String:Any] {
            try VlinkerCore.event(handle, ["op":"rx", "bytes":Array((text + ">").utf8)])
        }
        XCTAssertEqual(try response("ELM327 v2.2\r")["command"] as? String, "ATE0")
        XCTAssertEqual(try response("ATE0\rOK\r")["command"] as? String, "VTI")
        XCTAssertEqual(try response("vLinker FD v2.2\r")["state"] as? String, "failed")
        XCTAssertEqual(try response("OK\r")["state"] as? String, "failed")
        XCTAssertNil(try response("OK\r")["result"])
    }
    func testVlinkerSharedWorkflowCancellationDoesNotGenerateAnotherCommand() throws {
        let handle = try XCTUnwrap(opensaab_vlinker_create(1))
        defer { opensaab_vlinker_destroy(handle) }
        _ = try VlinkerCore.event(handle, ["op":"start"])
        let cancelled = try VlinkerCore.event(handle, ["op":"cancel"])
        XCTAssertEqual(cancelled["state"] as? String, "failed")
        XCTAssertNil(cancelled["command"])
        XCTAssertNil(cancelled["result"])
        XCTAssertEqual(try VlinkerCore.event(handle, ["op":"tick"])["state"] as? String, "failed")
    }
    @MainActor
    func testSentReportColdRestoreShowsReceiptAndRequiresNewPreparation() async throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer {try? FileManager.default.removeItem(at:root)}
        let report=try ProductCore.call(root:root,op:"support",fields:["action":"support_collect","description":"Synthetic sent-report cold restoration","host":["platform":"ios","arch":"arm64","version":"0.1.1","build":"8"]])
        let stored=try ProductCore.call(root:root,op:"support",fields:["action":"support_receipt","saved_id":report["id"]!,"reviewed_text":report["text"]!,"status":201,"body":"{\"stored\":true,\"report_id\":\"OS-000000000000000000000000\"}"])
        XCTAssertEqual(stored["delivery_recorded"] as? Bool,true)
        let model=ProductModel(root:root)
        for _ in 0..<100 { if !model.savedReportID.isEmpty {break};try await Task.sleep(for:.milliseconds(20)) }
        XCTAssertEqual(model.reviewedReport,report["text"] as? String)
        XCTAssertEqual(model.receipt,"OS-000000000000000000000000")
        XCTAssertEqual(model.supportMessage,"Already sent. Receipt: OS-000000000000000000000000")
        XCTAssertFalse(model.uploadConsent)
        // The sender and button share this guard; assert it without making a request.
        model.uploadConsent=true
        XCTAssertFalse(model.canSendReviewedReport)
        XCTAssertEqual(model.supportMessage,"Already sent. Receipt: OS-000000000000000000000000")
        model.supportDescription="Synthetic new incident"
        await model.prepareReport()
        XCTAssertNotEqual(model.savedReportID,report["id"] as? String)
        XCTAssertTrue(model.receipt.isEmpty)
        XCTAssertFalse(model.uploadConsent)
        XCTAssertTrue(model.supportMessage.contains("Prepared locally"))
    }
    @MainActor
    func testNativeKeyboardCommandsDriveOriginalMenusAndReleaseFocus() async throws {
        let model = EmulatorModel()
        XCTAssertTrue(model.ready, "Provision private simulator firmware for native menu integration")
        let view = FirmwareKeyboard.KeyboardView(frame: .zero)
        let window = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }.first { $0.isKeyWindow })
        window.addSubview(view)
        var sent = [String]()
        view.send = { name in
            sent.append(name)
            if let encoder = ProductContract.current.key_encoders[name] { model.key(encoder) }
        }
        view.active = true; view.updateFocus()
        XCTAssertTrue(view.isFirstResponder)
        defer { view.active = false; view.updateFocus(); view.removeFromSuperview(); model.stop() }
        func wait(_ condition: () -> Bool) async throws {
            for _ in 0..<300 {
                if condition() { return }
                try await Task.sleep(for: .milliseconds(100))
            }
            XCTFail("Original firmware did not reach the expected state")
        }
        func command(_ input: String) throws {
            let command = try XCTUnwrap(view.keyCommands?.first { $0.input == input })
            XCTAssertTrue(UIApplication.shared.sendAction(try XCTUnwrap(command.action), to: view, from: command, for: nil))
        }
        model.start(); try await wait { model.screen.contains("Press [ENTER]") }
        try command("\r"); try await wait { model.screen.contains("Main Menu") }
        let initial = model.frame?.pngData()
        XCTAssertNotNil(initial)
        try command(UIKeyCommand.inputDownArrow); try await wait { model.frame?.pngData() != initial }
        try command(UIKeyCommand.inputUpArrow); try await wait { model.frame?.pngData() == initial }
        try command("\r"); try await wait { model.screen.contains("Model Year") }
        try command(UIKeyCommand.inputEscape); try await wait { model.screen.contains("Main Menu") }
        try command("\u{3}"); try await wait { model.screen.contains("Model Year") }
        try command(UIKeyCommand.inputEscape); try await wait { model.screen.contains("Main Menu") }
        let savedCommand = try XCTUnwrap(view.keyCommands?.first { $0.input == "\r" })
        let count = sent.count
        view.active = false; view.updateFocus()
        XCTAssertFalse(view.isFirstResponder); XCTAssertNil(view.keyCommands)
        _ = UIApplication.shared.sendAction(try XCTUnwrap(savedCommand.action), to: view, from: savedCommand, for: nil)
        XCTAssertEqual(sent.count, count, "Inactive firmware must not consume a dialog's Return")
        view.active = true; view.updateFocus(); XCTAssertTrue(view.isFirstResponder)
        try command("\r"); try await wait { model.screen.contains("Model Year") }
        try command(UIKeyCommand.inputLeftArrow); try command(UIKeyCommand.inputRightArrow)
        XCTAssertEqual(Array(sent.suffix(2)), ["LEFT", "RIGHT"])
        let stopped = expectation(description: "Clean native stop")
        model.stop { stopped.fulfill() }
        await fulfillment(of: [stopped], timeout: 5)
    }

    func testInterfaceResourcesAndMissingResourceRecovery() throws {
        let embedded = ProductContract.embeddedData
        XCTAssertFalse(embedded.isEmpty)
        let url = try XCTUnwrap(Bundle.main.url(forResource: "interface-contract", withExtension: "json"))
        XCTAssertEqual(try Data(contentsOf: url), embedded)
        let bundled = ProductContract.load(resourceURL: url)
        let missing = ProductContract.load(resourceURL: nil)
        XCTAssertTrue(bundled.available)
        XCTAssertTrue(missing.available)
        XCTAssertEqual(missing.labels, bundled.labels)
        XCTAssertEqual(missing.key_encoders, bundled.key_encoders)
        let bad = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: bad) }
        try Data("{broken".utf8).write(to: bad)
        XCTAssertEqual(ProductContract.load(resourceURL: bad).labels, bundled.labels)
        XCTAssertFalse(ProductContract.load(resourceURL: nil, embedded: Data()).available)
        XCTAssertNil(ApprovedLogo.load(url: nil))
        XCTAssertNil(ApprovedLogo.load(url: bad))
        XCTAssertNotNil(ApprovedLogo.load(url: Bundle.main.url(forResource: "OpenSAABLogo", withExtension: "png")))
    }

    func testStartupLabelsIgnorePlatformMetadataAndRejectMalformedLabels() throws {
        var shared = try XCTUnwrap(JSONSerialization.jsonObject(with: ProductContract.embeddedData) as? [String: Any])
        var startup = try XCTUnwrap(shared["adapter_startup"] as? [String: Any])
        XCTAssertNotNil(startup["android_bluetooth"] as? [String: Any])
        startup["future_transport"] = ["capabilities": ["discovery"], "schema": 2] as [String: Any]
        shared["adapter_startup"] = startup
        let valid = ProductContract.load(resourceURL: nil, embedded: try JSONSerialization.data(withJSONObject: shared))
        XCTAssertTrue(valid.available)
        XCTAssertEqual(valid.adapter_startup?.select_adapter, startup["select_adapter"] as? String)
        XCTAssertEqual(valid.adapter_startup?.vlinker_label, startup["vlinker_label"] as? String)
        XCTAssertEqual(valid.adapter_startup?.cancel, startup["cancel"] as? String)
        // Required UI labels remain strictly typed; metadata tolerance must not
        // allow malformed labels to reach the normal workspace.
        startup["cancel"] = ["invalid": true]
        shared["adapter_startup"] = startup
        XCTAssertFalse(ProductContract.load(resourceURL: nil, embedded: try JSONSerialization.data(withJSONObject: shared)).available)
    }

    func testAndroidMenuContractAndOfflineShortcutRejection() throws {
        let contract = ProductContract.current
        XCTAssertEqual(contract.menus.actions.map(\.id), ["security_access", "ecu_info", "original_menus", "engine_codes", "read_dtc", "clear_dtc", "engine_data", "saved_reports", "vehicle_details", "expand", "app_menu"])
        XCTAssertEqual(contract.menus.app.map(\.id), ["stop", "offline", "firmware", "library", "preferences", "advanced", "report", "console", "updates", "about", "help"])
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        for target in ["security", "ecu_info", "read_dtc", "clear_dtc", "engine_data"] {
            let result = try ProductCore.call(root: root, op: "navigation", fields: ["target": target, "vin": "", "full_control": false])
            XCTAssertEqual(result["active"] as? Bool, false)
            XCTAssertTrue(result["key"] == nil || result["key"] is NSNull)
        }
    }

    func testScrollPreferenceUsesCommonKeyMappings() throws {
        let contract = ProductContract.current
        let gestures = contract.gesture_scrolling
        XCTAssertFalse(gestures.default_natural, "Preserve the existing Android swipe direction by default")
        for (natural, up, down) in [(false, UInt8(9), UInt8(12)), (true, UInt8(12), UInt8(9))] {
            let upKey = try XCTUnwrap(gestures.key(swipeUp: true, natural: natural))
            let downKey = try XCTUnwrap(gestures.key(swipeUp: false, natural: natural))
            XCTAssertEqual(contract.key_encoders[upKey], up)
            XCTAssertEqual(contract.key_encoders[downKey], down)
        }
        XCTAssertEqual(contract.key_encoders["UP"], 9)
        XCTAssertEqual(contract.key_encoders["DOWN"], 12)
        XCTAssertEqual(contract.key_encoders["ENTER"], 16)
    }

    func testHTTPSBoundsAndRefusesHTTPBeforeTransmission() async throws {
        let config=URLSessionConfiguration.ephemeral;config.protocolClasses=[CaptureProtocol.self]
        func fetch(_ path:String,_ limit:Int) async -> Result<(Data,Int),Error> {
            await withCheckedContinuation {cont in
                let client=BoundedHTTPS()
                client.run(URLRequest(url:URL(string:path)!),limit:limit,configuration:config){result in cont.resume(returning:result)}
            }
        }
        switch await fetch("https://example.invalid/ok",8) {
        case .success(let result):XCTAssertEqual(result.0.count,4);XCTAssertEqual(result.1,200)
        case .failure(let e):XCTFail(e.localizedDescription)
        }
        if case .success = await fetch("https://example.invalid/oversize",8) {XCTFail("Oversize response accepted")}
        if case .success = await fetch("https://example.invalid/chunked",8) {XCTFail("Streaming size bound ignored")}
        let before=CaptureProtocol.received
        if case .success = await fetch("http://example.invalid/ok",8) {XCTFail("HTTP accepted")}
        XCTAssertEqual(CaptureProtocol.received,before)
    }
    func testHTTPSCancellationAndRedirectRefusal() async {
        let config=URLSessionConfiguration.ephemeral;config.protocolClasses=[CaptureProtocol.self]
        let client=BoundedHTTPS()
        let result:Result<(Data,Int),Error> = await withCheckedContinuation {continuation in
            client.run(URLRequest(url:URL(string:"https://example.invalid/hang")!),limit:8,configuration:config){continuation.resume(returning:$0)}
            DispatchQueue.global().asyncAfter(deadline:.now()+0.1){client.cancel()}
        }
        if case .success = result {XCTFail("Cancelled request succeeded")}
        let url=URL(string:"https://example.invalid/")!
        let task=URLSession.shared.dataTask(with:url)
        let response=HTTPURLResponse(url:url,statusCode:302,httpVersion:nil,headerFields:nil)!
        client.urlSession(URLSession.shared,task:task,willPerformHTTPRedirection:response,newRequest:URLRequest(url:URL(string:"https://other.invalid/")!)){forwarded in XCTAssertNil(forwarded)}
    }
    @MainActor
    func testDownloadReadinessRequiresAllSupportFiles() async throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer {try? FileManager.default.removeItem(at:root)}
        let model=EmulatorModel(root:root)
        await model.product.refresh()
        model.product.selectLanguage("en")
        model.product.selection="tech2win_card_saab_nao_v9.250_en"
        let readyWithoutSupport=await model.downloadFirmware()
        XCTAssertFalse(readyWithoutSupport, "Downloading a card must not hide missing support files")
        XCTAssertEqual(model.present, ["card.bin"])
        XCTAssertEqual(model.missingComponents, ["eprom.bin", "opsys.dwn", "candi.bin"])
        XCTAssertTrue(model.setupStatus.contains("Diagnostic image selected"))
        XCTAssertTrue(model.setupStatus.contains("opsys.dwn"))
        let source=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0].appendingPathComponent("ImportTest")
        for name in ["opsys.dwn", "eprom.bin", "candi.bin"] {
            try await model.product.install(source.appendingPathComponent(name),component:name)
            model.refresh()
        }
        XCTAssertTrue(model.ready)
        let existing=try Data(contentsOf:model.firmware.appendingPathComponent("card.bin"))
        let readyAfterDownload=await model.downloadFirmware()
        XCTAssertTrue(readyAfterDownload, "A verified download with all inputs should complete setup")
        XCTAssertEqual(try Data(contentsOf:model.firmware.appendingPathComponent("card.bin")),existing)
        XCTAssertFalse(model.running, "Setup must not silently start a session")
    }
    @MainActor
    func testUnavailableDownloadSelectionExplainsFailure() async {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer {try? FileManager.default.removeItem(at:root)}
        let model=EmulatorModel(root:root)
        await model.product.refresh()
        model.product.selection="missing-selection"
        let completed=await model.downloadFirmware()
        XCTAssertFalse(completed)
        XCTAssertEqual(model.product.error,"Choose an available diagnostic language and software version.")
        XCTAssertFalse(model.ready)
    }
    func testPinnedCatalogDownloadAndNativeActivation() async throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer{try? FileManager.default.removeItem(at:root)}
        let state=try ProductCore.call(root:root,op:"state")
        let firmware=try XCTUnwrap(state["firmware"] as? [String:Any])
        let catalog=try XCTUnwrap(firmware["catalog"] as? [String:Any])
        let entries=try XCTUnwrap(catalog["entries"] as? [[String:Any]])
        let entry=try XCTUnwrap(entries.first(where:{$0["id"] as? String == "tech2win_card_saab_nao_v9.250_en"}))
        let url=try XCTUnwrap(URL(string:entry["url"] as? String ?? ""))
        let result:(Data,Int)=try await withCheckedThrowingContinuation{cont in
            let client=BoundedHTTPS();client.run(URLRequest(url:url),limit:40*1024*1024){cont.resume(with:$0)}
        }
        XCTAssertEqual(result.1,200)
        let archive=root.appendingPathComponent("download.zip")
        try FileManager.default.createDirectory(at:root,withIntermediateDirectories:true)
        try result.0.write(to:archive)
        let activated=try ProductCore.call(root:root,op:"install",fields:["input":archive.path,"component":"card.bin","selection":entry["id"]!])
        XCTAssertEqual((activated["active"] as? [String:Any])?["id"] as? String,entry["id"] as? String)
        let info=try ProductCore.call(root:root,op:"state")
        XCTAssertEqual((info["security"] as? [String:Any])?["vehicle_access_verified"] as? Bool,false)
    }
    func testNativeReportFrozenRetryAndOfflineStatus() throws {
        let root=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer {try? FileManager.default.removeItem(at:root)}
        let host:[String:Any]=["platform":"ios","arch":"arm64","version":"0.1.1","build":"2","model":"iPhone18,1","os_version":"27.0"]
        let report=try ProductCore.call(root:root,op:"support",fields:["action":"support_collect","description":"Synthetic native test; TESTVEH1CLE000001","host":host])
        let text=try XCTUnwrap(report["text"] as? String)
        XCTAssertFalse(text.contains("TESTVEH1CLE000001"))
        let value=try XCTUnwrap(JSONSerialization.jsonObject(with:Data(text.utf8)) as? [String:Any])
        XCTAssertEqual(value["platform"] as? String,"ios")
        XCTAssertEqual(value["model"] as? String,"iPhone18,1")
        let status=try XCTUnwrap(value["security_status"] as? [String:Any])
        XCTAssertNil(status["status_utc"])
        XCTAssertEqual(status["vehicle_access_verified"] as? Bool,false)
        let resume=try ProductCore.call(root:root,op:"support_resume")
        XCTAssertEqual(resume["text"] as? String,text)
        let run=root.appendingPathComponent("runs/synthetic")
        try FileManager.default.createDirectory(at:run,withIntermediateDirectories:true)
        try Data("DTC Information\nACC B0260 06 Vent Door Motor Left\n1 / 2\n".utf8).write(to:run.appendingPathComponent("screen.txt"))
        try Data("{\"platform\":\"ios\",\"adapter\":\"Offline\"}".utf8).write(to:run.appendingPathComponent("dtc-context.json"))
        let captured=try ProductCore.call(root:root,op:"reports",fields:["action":"observe","run":run.path])
        let reportID=try XCTUnwrap(captured["id"] as? String)
        let list=try ProductCore.call(root:root,op:"reports",fields:["action":"list"])
        XCTAssertEqual((list["reports"] as? [[String:String]])?.first?["id"],reportID)
        let dtc=try ProductCore.call(root:root,op:"reports",fields:["action":"read","id":reportID])
        XCTAssertTrue((dtc["text"] as? String ?? "").contains("B0260"))
        XCTAssertEqual(captured["partial"] as? Bool,true)
        let bad=try ProductCore.call(root:root,op:"support",fields:["action":"support_receipt","status":200,"body":"{\"stored\":true,\"report_id\":\"OS-000000000000000000000000\"}"])
        XCTAssertEqual(bad["stored"] as? Bool,false)
        let good=try ProductCore.call(root:root,op:"support",fields:["action":"support_receipt","status":201,"body":"{\"stored\":true,\"report_id\":\"OS-000000000000000000000000\"}"])
        XCTAssertEqual(good["stored"] as? Bool,true)
    }
}
