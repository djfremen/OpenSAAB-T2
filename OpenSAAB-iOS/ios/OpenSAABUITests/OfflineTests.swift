// SPDX-License-Identifier: MPL-2.0
import XCTest
final class OfflineTests: XCTestCase {
    func testAndroidAlignedWorkspaceLayoutAndOriginalMenus() throws {
        let connect=app.buttons["connect-start"], offline=app.buttons["offline-start"]
        XCTAssertTrue(connect.waitForExistence(timeout:5))
        XCTAssertGreaterThan(connect.frame.width,300)
        XCTAssertGreaterThanOrEqual(offline.frame.minY,connect.frame.maxY)
        XCTAssertTrue(app.buttons["app-menu"].isHittable)
        XCTAssertFalse(app.buttons["firmware-selection"].exists)
        XCTAssertGreaterThan(app.otherElements["firmware-screen"].frame.height,300)
        screenshot("ios-ready-aligned")
        offline.tap(); screenContains("Press [ENTER]"); key("ENTER"); screenContains("Main Menu")
        action("Expand screen")
        XCTAssertTrue(app.buttons["key-EXIT"].isHittable)
        screenshot("ios-expanded-controls-aligned")
        app.buttons["expand"].tap()
        XCUIDevice.shared.orientation = .landscapeLeft
        let rotated=NSPredicate { _,_ in self.app.windows.firstMatch.frame.width>self.app.windows.firstMatch.frame.height }
        expectation(for:rotated,evaluatedWith:app.windows.firstMatch);waitForExpectations(timeout:10)
        XCTAssertTrue(app.buttons["app-menu"].isHittable)
        XCTAssertTrue(app.buttons["key-EXIT"].isHittable)
        screenshot("ios-wide-controls-aligned")
        action("Stop emulation")
        XCUIDevice.shared.orientation = .portrait
    }
    func testNormalConnectPickerCancelKeepsOriginalOfflineMenus() throws {
        let connect = app.buttons["connect-start"]
        XCTAssertTrue(connect.waitForExistence(timeout:5)); XCTAssertTrue(connect.isEnabled)
        connect.tap()
        XCTAssertTrue(app.buttons["Carista EVO / vLinker MC+ · Bluetooth"].waitForExistence(timeout:5))
        screenshot("chipsoft-style-adapter-picker")
        app.buttons["Cancel"].tap()
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        XCTAssertGreaterThanOrEqual(app.buttons["offline-start"].frame.minY,app.buttons["connect-start"].frame.maxY)
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        key("ENTER"); screenContains("Main Menu")
        screenshot("original-offline-menu-after-picker-cancel")
        action("Stop emulation")
    }
    func testVlinkerNormalChipsoftStartupVIN() throws {
        #if targetEnvironment(simulator)
        guard ProcessInfo.processInfo.environment["OPENSAAB_TEST_VLINKER_LIVE"] == "1" else {
            throw XCTSkip("Live startup test requires an explicitly enabled local Mac Bluetooth helper")
        }
        let connect = app.buttons["connect-start"]
        XCTAssertTrue(connect.waitForExistence(timeout:5)); XCTAssertTrue(connect.isEnabled)
        screenshot("opensaab-before-normal-connect")
        connect.tap()
        let selected = app.buttons["Carista EVO / vLinker MC+ · Bluetooth"]
        XCTAssertTrue(selected.waitForExistence(timeout:5))
        selected.tap() // One explicit vehicle read; no automatic retry.
        let summary = app.buttons["session-summary"]
        expectation(for:NSPredicate(format:"label CONTAINS 'VIN: YS3'"),evaluatedWith:summary)
        waitForExpectations(timeout:40)
        XCTAssertEqual(app.buttons.matching(identifier:"session-summary").count,1)
        XCTAssertGreaterThanOrEqual(summary.frame.height,64)
        let range = try XCTUnwrap(summary.label.range(of:"VIN: YS3[A-HJ-NPR-Z0-9]{14}",options:.regularExpression))
        let observedVIN = String(summary.label[range])
        XCTAssertEqual(observedVIN.count,22)
        if let expected = ProcessInfo.processInfo.environment["OPENSAAB_TEST_BENCH_VIN"] { XCTAssertEqual(observedVIN,"VIN: " + expected) }
        let status = app.staticTexts["connection-status"]
        expectation(for:NSPredicate(format:"label CONTAINS 'firmware transport is not implemented'"),evaluatedWith:status)
        waitForExpectations(timeout:15)
        XCTAssertTrue(summary.label.contains("V"), "Observed adapter voltage missing")
        if let model = ProcessInfo.processInfo.environment["OPENSAAB_TEST_ADAPTER_LABEL"] { XCTAssertTrue(summary.label.contains(model)) }
        XCTAssertTrue(app.buttons["connect-start"].isEnabled)
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        XCTAssertTrue(app.images["opensaab-logo"].isHittable)
        screenshot("opensaab-normal-startup-fresh-vin-after-release")
        summary.tap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format:"label == %@",observedVIN)).firstMatch.waitForExistence(timeout:5))
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format:"label CONTAINS 'B207R'")).firstMatch.exists)
        screenshot("normal-startup-vehicle-details")
        app.buttons["Done"].tap()
        app.buttons["offline-start"].tap()
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
        screenContains("Press [ENTER]"); key("ENTER"); screenContains("Main Menu")
        screenshot("offline-session-does-not-inherit-live-vin")
        action("Stop emulation")
        app.terminate(); app.launch()
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"),"Saved history cannot establish a current connection after relaunch")
        #else
        throw XCTSkip("Mac Bluetooth helper qualification is limited to the simulator")
        #endif
    }
    func testNanoUSBBridgeFreshVINAndReleasedAdapter() throws {
        #if targetEnvironment(simulator)
        guard ProcessInfo.processInfo.environment["OPENSAAB_TEST_USB_BRIDGE_LIVE"] == "1" else {throw XCTSkip("Explicit real bench and authenticated M4 bridge opt-in required")}
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
        let connect=app.buttons["connect-start"];XCTAssertTrue(connect.waitForExistence(timeout:5));connect.tap()
        let bridge=app.buttons["USB adapter bridge"];XCTAssertTrue(bridge.waitForExistence(timeout:5));bridge.tap()
        let summary=app.buttons["session-summary"]
        expectation(for:NSPredicate(format:"label CONTAINS 'VIN: YS3'"),evaluatedWith:summary);waitForExpectations(timeout:40)
        let range=try XCTUnwrap(summary.label.range(of:"VIN: YS3[A-HJ-NPR-Z0-9]{14}",options:.regularExpression))
        XCTAssertEqual(String(summary.label[range]).count,22)
        XCTAssertTrue(summary.label.contains("VXDIAG Nano"))
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        screenshot("nano-usb-bridge-fresh-vin-after-native-cleanup")
        summary.tap();XCTAssertTrue(app.staticTexts["vehicle-vin"].waitForExistence(timeout:5))
        screenshot("nano-usb-bridge-current-vehicle-details");app.buttons["Done"].tap()
        app.terminate();app.launch()
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"),"Saved history cannot become current identification after relaunch")
        #else
        throw XCTSkip("Physical iPhone USB bridge remains unqualified")
        #endif
    }
    func testHscanProbeControlsWithoutVehicleRequest() throws {
        app.buttons["app-menu"].tap();tapMenu("HS-CAN ECM probe")
        for id in ["hscan-read-info","hscan-read-codes"] {let button=app.buttons[id];XCTAssertTrue(button.waitForExistence(timeout:5));XCTAssertTrue(button.isEnabled);XCTAssertTrue(button.isHittable)}
        XCTAssertFalse(app.staticTexts["hscan-result"].exists)
        XCTAssertEqual(app.staticTexts["vlinker-status"].label,"No Bluetooth session started.")
        screenshot("ios-hscan-ready")
        app.buttons["Done"].tap();XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
    }
    private func hscanProbe(_ codes: Bool) throws {
        #if targetEnvironment(simulator)
        guard ProcessInfo.processInfo.environment["OPENSAAB_TEST_HSCAN_LIVE"] == "1" else {throw XCTSkip("Explicit powered-bench HS-CAN opt-in required")}
        app.buttons["app-menu"].tap();tapMenu("HS-CAN ECM probe")
        let read=app.buttons[codes ? "hscan-read-codes" : "hscan-read-info"]
        XCTAssertTrue(read.waitForExistence(timeout:5));XCTAssertTrue(read.isHittable);read.tap()
        let result=app.staticTexts["hscan-result"]
        XCTAssertTrue(result.waitForExistence(timeout:40),app.staticTexts["vlinker-status"].label)
        XCTAssertTrue(result.label.contains("VIN: YS3"));XCTAssertTrue(result.label.contains("Adapter connection closed"))
        XCTAssertTrue(read.isEnabled)
        if codes {XCTAssertTrue(result.label.contains("complete report"));XCTAssertTrue(result.label.contains("Codes not cleared"))}
        else {for label in ["ECM software:","ECM hardware:","Codefile version:","Calibration set:","ECM software version ID:","Saab part number:","Adapter FW:"] {XCTAssertTrue(result.label.contains(label),label)}}
        screenshot(codes ? "ios-hscan-engine-codes" : "ios-hscan-ecm-information")
        app.buttons["Done"].tap();XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
        #else
        throw XCTSkip("M4 helper qualification is simulator-only")
        #endif
    }
    func testHscanECMInformation() throws {try hscanProbe(false)}
    func testHscanEngineCodes() throws {try hscanProbe(true)}
    func testSavedHscanReportsReopenAfterRelaunchWithoutConnection() throws {
        guard ProcessInfo.processInfo.environment["OPENSAAB_TEST_HSCAN_SAVED"] == "1" else { throw XCTSkip("A completed installed-app ECM report is required") }
        app.terminate(); app.launch()
        XCTAssertFalse(app.buttons["session-summary"].label.contains("VIN:"))
        app.buttons["app-menu"].tap();tapMenu("HS-CAN ECM probe")
        let saved=app.buttons["hscan-saved-reports"]
        XCTAssertTrue(saved.waitForExistence(timeout:5))
        expectation(for:NSPredicate(format:"hittable == true"),evaluatedWith:saved)
        waitForExpectations(timeout:5)
        saved.tap()
        let report = app.buttons.matching(NSPredicate(format:"label BEGINSWITH 'Engine codes — HS-CAN'")).firstMatch
        XCTAssertTrue(report.waitForExistence(timeout:10));report.tap()
        let text=app.staticTexts["saved-dtc-report-text"]
        XCTAssertTrue(text.waitForExistence(timeout:5))
        for expected in ["Saved observation", "Complete ECM current/history", "Read at (UTC)", "No codes cleared", "ECM-only coverage"] { XCTAssertTrue(text.label.contains(expected),expected) }
        let export=app.buttons["Export / share report"]
        for _ in 0..<8 { if export.isHittable { break };app.swipeUp() }
        XCTAssertTrue(export.isHittable)
        screenshot("ios-saved-hscan-report-after-relaunch")
    }
    func testVlinkerSimulatorBenchVIN() throws {
        #if targetEnvironment(simulator)
        guard ProcessInfo.processInfo.environment["OPENSAAB_TEST_VLINKER_LIVE"] == "1" else {
            throw XCTSkip("Live bench VIN test requires an explicitly enabled local Mac relay")
        }
        action("Adapter & advanced tools")
        tapMenu("Adapters")
        let read = app.buttons["vlinker-read-vin"]
        XCTAssertTrue(read.waitForExistence(timeout: 5))
        XCTAssertTrue(read.isEnabled, "The Debug simulator must enable the local Mac Bluetooth test")
        XCTAssertTrue(read.isHittable)
        screenshot("vlinker-simulator-before-read")
        read.tap() // One explicit request; this test never retries a vehicle command.
        let vin = app.staticTexts["vlinker-vin"]
        XCTAssertTrue(vin.waitForExistence(timeout: 40), app.debugDescription)
        XCTAssertEqual(vin.label.count, 17)
        XCTAssertTrue(vin.label.hasPrefix("YS3"))
        if let expected = ProcessInfo.processInfo.environment["OPENSAAB_TEST_BENCH_VIN"] { XCTAssertEqual(vin.label, expected) }
        XCTAssertTrue(app.staticTexts["vlinker-status"].label.hasPrefix("ECM VIN: "))
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format:"label BEGINSWITH 'Saved test: '")).firstMatch.exists)
        screenshot("vlinker-simulator-live-vin-and-cleanup")
        #else
        throw XCTSkip("Mac relay qualification is limited to the simulator")
        #endif
    }
    func testVlinkerBenchKeepsOpenSAABBrandingAndWorkspace() throws {
        XCTAssertTrue(app.otherElements["firmware-screen"].waitForExistence(timeout: 5))
        screenshot("opensaab-workspace-before-adapter-test")
        action("Adapter & advanced tools")
        tapMenu("Adapters")
        XCTAssertTrue(app.buttons["vlinker-read-vin"].waitForExistence(timeout: 5))
        screenshot("opensaab-branded-adapter-test")
        XCTAssertTrue(app.images.matching(identifier: "opensaab-logo").allElementsBoundByIndex.contains { $0.isHittable })
        XCTAssertTrue(app.staticTexts.matching(identifier: "OpenSAAB T2").allElementsBoundByIndex.contains { $0.isHittable })
        XCTAssertEqual(app.staticTexts["vlinker-status"].label, "No Bluetooth session started.")
        app.buttons["Done"].tap()
        XCTAssertTrue(app.buttons["app-menu"].isHittable)
        XCTAssertTrue(app.otherElements["firmware-screen"].isHittable)
        screenshot("opensaab-workspace-after-adapter-test")
    }
    private var app: XCUIApplication!
    override func setUpWithError() throws {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .portrait
        app = XCUIApplication(); app.launchArguments=["-automaticUpdates","NO"];app.launch()
    }
    private var screen: XCUIElement { app.otherElements["firmware-screen"] }
    private func screenContains(_ text: String, timeout: TimeInterval = 45) {
        let predicate = NSPredicate(format: "value CONTAINS[c] %@", text)
        expectation(for: predicate, evaluatedWith: screen)
        waitForExpectations(timeout: timeout)
    }
    private func screenshot(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot()); attachment.name = name
        attachment.lifetime = .keepAlways; add(attachment)
    }
    private func key(_ label: String) {
        app.buttons["keypad"].tap()
        let key = app.buttons["key-" + label]
        XCTAssertTrue(key.waitForExistence(timeout: 5)); key.tap()
        app.buttons["Done"].tap()
    }

    private func pickImportFile(_ filename: String) {
        XCTAssertTrue(app.buttons["Cancel"].waitForExistence(timeout: 15))
        let file = app.cells.matching(NSPredicate(format: "label BEGINSWITH %@", filename)).firstMatch
        if !file.exists {
            if app.buttons["Browse"].exists { app.buttons["Browse"].tap() }
            let phone = app.cells.matching(NSPredicate(format: "label CONTAINS 'On My iPhone'")).firstMatch
            if phone.exists { phone.tap() }
            let container = app.cells.matching(NSPredicate(format: "label BEGINSWITH 'OpenSAAB T2'")).firstMatch
            if container.waitForExistence(timeout: 5) { container.tap() }
            let folder = app.cells.matching(NSPredicate(format: "label BEGINSWITH 'ImportTest'")).firstMatch
            if folder.waitForExistence(timeout: 5) { folder.tap() }
        }
        if !file.waitForExistence(timeout: 5) { screenshot("import-browser-failure"); print("IMPORT_FILE_TREE " + app.debugDescription) }
        XCTAssertTrue(file.exists); file.tap()
        if app.buttons["Open"].exists { app.buttons["Open"].tap() }
    }
    private func tapMenu(_ label: String) {
        let matches = app.buttons.matching(NSPredicate(format: "label == %@", label))
        for _ in 0..<8 {
            if let button = matches.allElementsBoundByIndex.first(where: { $0.isHittable }) { button.tap(); return }
            app.swipeUp()
        }
        XCTFail("Visible menu entry: " + label + "\n" + app.debugDescription)
    }
    private func action(_ label: String) {
        let appItems = ["Firmware selection", "Firmware library", "Preferences", "Adapter & advanced tools", "Report issue", "Console", "Check for updates", "About / Support", "Firmware controls help", "Stop emulation"]
        if appItems.contains(label) { app.buttons["app-menu"].tap() }
        else { app.buttons["actions"].tap() }
        tapMenu(label)
    }
    func testInstalledHomeScreenIconLaunchesApp() throws {
        app.terminate()
        XCUIDevice.shared.press(.home)
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let icon = springboard.icons["OpenSAAB T2"]
        for _ in 0..<5 {
            if icon.waitForExistence(timeout: 2), icon.isHittable { break }
            springboard.swipeLeft()
        }
        XCTAssertTrue(icon.isHittable, "Installed OpenSAAB T2 icon is visible on the Home Screen")
        screenshot("installed-opensaab-home-screen-icon")
        icon.tap()
        XCTAssertTrue(app.buttons["app-menu"].waitForExistence(timeout: 10), "Home Screen icon opens the installed app")
        screenshot("icon-launches-opensaab-setup")
    }

    func testAndroidLedActionsAppMenuAndUnavailableDiagnostics() throws {
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        screen.press(forDuration: 0.7); screenContains("Main Menu")
        let main = displayPixels
        for label in ["Get security access", "ECU information", "Read engine codes — HS-CAN", "Read DTC", "Engine Data"] {
            action(label)
            XCTAssertTrue(app.buttons["OK"].waitForExistence(timeout: 5), label)
            XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS[c] 'adapter'")).firstMatch.exists)
            screenshot("unavailable-" + label)
            app.buttons["OK"].tap(); app.buttons["Done"].tap()
            displayMatches(main, equal: true)
        }
        action("Clear DTC")
        XCTAssertTrue(app.buttons["Cancel"].waitForExistence(timeout: 5))
        screenshot("clear-dtc-human-confirmation")
        app.buttons["Cancel"].tap()
        tapMenu("Clear DTC"); app.buttons["Continue"].tap()
        XCTAssertTrue(app.buttons["OK"].waitForExistence(timeout: 5)); app.buttons["OK"].tap()
        app.buttons["Done"].tap(); displayMatches(main, equal: true)
        action("Original menus"); screenContains("Main Menu")
        action("Vehicle and security details")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'auth_status'")).firstMatch.waitForExistence(timeout: 5))
        app.buttons["Done"].tap()
        action("App menu"); tapMenu("Firmware controls help")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'does not stop emulation'")).firstMatch.waitForExistence(timeout: 5))
        screenshot("android-controls-help"); app.buttons["Done"].tap()
        action("Adapter & advanced tools"); tapMenu("USB tests")
        XCTAssertTrue(app.buttons["OK"].waitForExistence(timeout: 5)); app.buttons["OK"].tap()
        tapMenu("Security Access Password")
        XCTAssertTrue(app.secureTextFields["Case-sensitive service password"].waitForExistence(timeout: 5))
        screenshot("native-keychain-password-preference"); app.buttons["Done"].tap()
        action("Report issue")
        app.swipeUp()
        XCTAssertTrue(app.buttons["send-support-report"].exists)
        XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
        screenshot("visible-report-send-review-required"); app.buttons["Done"].tap()
        action("Stop emulation")
        XCTAssertTrue(app.buttons["offline-start"].waitForExistence(timeout: 5))
    }
    func testReportActionsStayVisibleWithKeyboardAndLongPreview() throws {
        action("Report issue")
        let send = app.buttons["send-support-report"]
        let prepare = app.buttons["Prepare report"]
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        XCTAssertTrue(send.isHittable, "Send remains visible before preparing")
        let description = app.textViews["report-description"]
        description.tap(); description.typeText("Synthetic report reachability test. No adapter or vehicle. " + String(repeating: "Review context. ", count: 15))
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5))
        XCTAssertTrue(send.isHittable, "Send stays above the keyboard")
        XCTAssertTrue(prepare.isHittable)
        screenshot("report-actions-visible-with-keyboard")
        prepare.tap()
        let prepared = NSPredicate(format: "label CONTAINS 'Prepared locally'")
        expectation(for: prepared, evaluatedWith: app.staticTexts["support-result"]); waitForExpectations(timeout: 10)
        XCTAssertFalse(app.keyboards.firstMatch.exists, "Preparing closes the keyboard")
        XCTAssertTrue(send.isHittable, "Long JSON cannot push Send offscreen")
        XCTAssertFalse(send.isEnabled, "Explicit consent still required")
        let consent = app.switches["I reviewed this report and agree to private upload"]
        XCTAssertTrue(consent.isHittable)
        app.swipeUp(); XCTAssertTrue(send.isHittable)
        screenshot("report-consent-before-tap")
        print("REPORT_CONSENT_FRAME " + String(describing:consent.frame) + " value=" + String(describing: consent.value))
        consent.coordinate(withNormalizedOffset:CGVector(dx:0.95,dy:0.5)).tap()
        let enabled = NSPredicate(format:"enabled == true")
        expectation(for:enabled,evaluatedWith:send);waitForExpectations(timeout:5)
        screenshot("report-send-visible-after-review")
        consent.coordinate(withNormalizedOffset:CGVector(dx:0.95,dy:0.5)).tap(); XCTAssertFalse(send.isEnabled)
        XCUIDevice.shared.orientation = .landscapeLeft
        let landscape = NSPredicate { _,_ in self.app.windows.firstMatch.frame.width > self.app.windows.firstMatch.frame.height }
        expectation(for:landscape,evaluatedWith:app);waitForExpectations(timeout:5)
        XCTAssertTrue(send.isHittable, "Actions remain reachable in landscape")
        screenshot("report-actions-landscape")
        XCUIDevice.shared.orientation = .portrait
        app.buttons["Done"].tap()
    }
    func testReportRotationDismissalAndRelaunchPreserveFrozenReview() throws {
        action("Report issue")
        let description = app.textViews["report-description"]
        description.tap()
        description.typeText("Synthetic local restoration/rotation test; no adapter or vehicle. " + String(repeating: "Review context. ", count: 20))
        let send = app.buttons["send-support-report"]
        XCTAssertTrue(send.isHittable, "Send remains reachable with the keyboard open")
        XCUIDevice.shared.orientation = .landscapeLeft
        let keyboardLandscape = NSPredicate { _,_ in
            let frame = self.app.windows.firstMatch.frame
            return frame.width > frame.height
        }
        expectation(for: keyboardLandscape, evaluatedWith: app); waitForExpectations(timeout: 5)
        _ = XCTWaiter.wait(for: [XCTestExpectation(description: "keyboard rotation settled")], timeout: 1)
        XCTAssertTrue(app.keyboards.firstMatch.exists)
        XCTAssertTrue(send.isHittable, "Landscape keyboard must not cover Send")
        XCTAssertTrue(app.buttons["Prepare report"].isHittable)
        screenshot("report-landscape-keyboard-actions")
        XCUIDevice.shared.orientation = .portrait
        app.buttons["Prepare report"].tap()
        let prepared = NSPredicate(format: "label CONTAINS 'Prepared locally'")
        expectation(for: prepared, evaluatedWith: app.staticTexts["support-result"])
        waitForExpectations(timeout: 10)
        let preview = app.staticTexts["support-report-preview"]
        let frozen = preview.label
        XCTAssertTrue(frozen.contains("Synthetic local restoration/rotation test"))
        XCTAssertNoThrow(try JSONSerialization.jsonObject(with: Data(frozen.utf8)))
        XCTAssertFalse(send.isEnabled)
        let consent = app.switches["I reviewed this report and agree to private upload"]
        func agree() {
            consent.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
            let enabled = NSPredicate(format: "enabled == true")
            expectation(for: enabled, evaluatedWith: send); waitForExpectations(timeout: 5)
        }
        func rotate(_ orientation: UIDeviceOrientation) {
            XCUIDevice.shared.orientation = orientation
            let landscape = orientation != .portrait
            let rotated = NSPredicate { _,_ in
                let frame = self.app.windows.firstMatch.frame
                return (frame.width > frame.height) == landscape
            }
            expectation(for: rotated, evaluatedWith: app); waitForExpectations(timeout: 5)
            _ = XCTWaiter.wait(for: [XCTestExpectation(description: "review rotation settled")], timeout: 1)
            XCTAssertEqual(preview.label, frozen, "Rotation must not regenerate the reviewed JSON")
            XCTAssertTrue(send.isHittable)
        }
        agree()
        rotate(.landscapeLeft); XCTAssertTrue(send.isEnabled)
        screenshot("report-frozen-review-landscape")
        rotate(.portrait); XCTAssertTrue(send.isEnabled)
        app.buttons["Done"].tap()
        action("Report issue")
        XCTAssertEqual(preview.label, frozen)
        XCTAssertFalse(send.isEnabled, "Reopening requires fresh upload consent")
        screenshot("report-reopened-consent-reset")
        agree()
        app.terminate(); app.launch()
        action("Report issue")
        let restored = NSPredicate(format: "label CONTAINS 'restored locally'")
        expectation(for: restored, evaluatedWith: app.staticTexts["support-result"])
        waitForExpectations(timeout: 10)
        XCTAssertEqual(preview.label, frozen, "Relaunch restores the exact frozen report")
        XCTAssertFalse(send.isEnabled, "Relaunch never restores upload consent")
        rotate(.landscapeRight); XCTAssertFalse(send.isEnabled)
        rotate(.portrait); XCTAssertFalse(send.isEnabled)
        screenshot("report-restored-exact-json-no-consent")
        app.buttons["Done"].tap()
    }
    func testRecordedSentReportRestoresWithoutUpload() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["OPENSAAB_TEST_SENT_REPORT_FIXTURE"] == "1",
                          "Requires a privately seeded synthetic local receipt; never sends a request")
        action("Report issue")
        let result=app.staticTexts["support-result"]
        let sent=NSPredicate(format:"label CONTAINS 'Already sent. Receipt: OS-000000000000000000000000'")
        expectation(for:sent,evaluatedWith:result);waitForExpectations(timeout:10)
        let preview=app.staticTexts["support-report-preview"]
        XCTAssertTrue(preview.label.contains("Synthetic recorded-delivery UI fixture"))
        let frozen=preview.label
        XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
        XCTAssertFalse(app.switches["I reviewed this report and agree to private upload"].exists)
        screenshot("local-sent-review-receipt-send-disabled")
        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
        XCTAssertEqual(preview.label,frozen)
        app.buttons["Done"].tap();app.terminate();app.launch()
        action("Report issue")
        expectation(for:sent,evaluatedWith:result);waitForExpectations(timeout:10)
        XCTAssertEqual(preview.label,frozen)
        XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
        screenshot("local-sent-review-cold-relaunch")
        app.buttons["Prepare report"].tap()
        expectation(for:NSPredicate(format:"label CONTAINS 'Prepared locally'"),evaluatedWith:result);waitForExpectations(timeout:10)
        XCTAssertTrue(app.switches["I reviewed this report and agree to private upload"].exists)
        XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
        app.buttons["Done"].tap()
    }
    func testConsentedInstalledAppReportUpload() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["OPENSAAB_TEST_LIVE_REPORT"] == "1",
                          "Explicit internal production report qualification only")
        action("Report issue")
        let retryReceipt = ProcessInfo.processInfo.environment["OPENSAAB_TEST_LIVE_RETRY_RECEIPT"]
        if retryReceipt == nil {
            let description = app.textViews["report-description"]
            description.tap()
            if let existing = description.value as? String, !existing.isEmpty {
                description.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: existing.count))
            }
            description.typeText("Internal Android/iOS interactive comparison: offline simulator, no vehicle or adapter. Testing reviewed report delivery; not a field crash or diagnostic success.")
            if app.buttons["Hide keyboard"].exists { app.buttons["Hide keyboard"].tap() }
            tapMenu("Prepare report")
            let prepared = NSPredicate(format: "label CONTAINS 'Prepared locally'")
            expectation(for: prepared, evaluatedWith: app.staticTexts["support-result"]); waitForExpectations(timeout: 10)
        } else {
            if app.staticTexts["support-result"].label.contains("Already sent.") {
                XCTAssertTrue(app.staticTexts["support-result"].label.contains(retryReceipt!))
                XCTAssertFalse(app.buttons["send-support-report"].isEnabled)
                screenshot("confirmed-report-restored-without-duplicate-send")
                app.buttons["Done"].tap()
                return
            }
            let restored = NSPredicate(format: "label CONTAINS 'restored locally'")
            expectation(for: restored, evaluatedWith: app.staticTexts["support-result"]); waitForExpectations(timeout: 10)
        }
        let consent = app.switches["I reviewed this report and agree to private upload"]
        for _ in 0..<30 { if consent.isHittable { break }; app.swipeUp() }
        XCTAssertTrue(consent.isHittable)
        consent.coordinate(withNormalizedOffset: CGVector(dx:0.95,dy:0.5)).tap()
        let send = app.buttons["send-support-report"]
        for _ in 0..<3 { if send.isHittable { break }; app.swipeUp() }
        let enabled = NSPredicate(format: "enabled == true")
        expectation(for: enabled, evaluatedWith: send); waitForExpectations(timeout: 5)
        XCTAssertTrue(send.isHittable); screenshot("reviewed-report-explicit-send"); send.tap()
        let confirmed = NSPredicate(format: "label CONTAINS 'Stored privately by OpenSAAB. Receipt:'")
        expectation(for: confirmed, evaluatedWith: app.staticTexts["support-result"]); waitForExpectations(timeout: 45)
        screenshot("confirmed-installed-ios-report-receipt")
        if let retryReceipt { XCTAssertTrue(app.staticTexts["support-result"].label.contains(retryReceipt), "Frozen report retry keeps its receipt") }
        print("IOS_REPORT_RECEIPT " + app.staticTexts["support-result"].label)
        app.buttons["Done"].tap()
    }
    func testProductSetupSecurityReviewAndReportRestore() throws {
        action("Firmware selection")
        XCTAssertTrue(app.buttons["Download and continue"].waitForExistence(timeout:5))
        XCTAssertTrue(app.buttons["Replace eprom.bin"].exists)
        app.buttons["Done"].tap()
        action("Vehicle and security details")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format:"label CONTAINS 'auth_status'")).firstMatch.waitForExistence(timeout:5))
        screenshot("security-details-offline-no-grant")
        app.buttons["Done"].tap()
        action("Adapter & advanced tools")
        app.buttons["Clear offset · refresh access"].tap()
        if !app.buttons["Clear security data"].waitForExistence(timeout:5) {print("RESET_TREE " + app.debugDescription)}
        XCTAssertTrue(app.buttons["Clear security data"].exists)
        screenshot("reset-explicit-confirmation")
        app.buttons["Cancel"].tap()
        app.buttons["Clear offset · refresh access"].tap()
        app.buttons["Clear security data"].tap()
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout:10))
        app.buttons["Done"].tap()
        action("Report issue")
        let description=app.textViews["report-description"]
        XCTAssertTrue(description.waitForExistence(timeout:5));description.tap();description.typeText("Synthetic iOS UI test: original menus, no adapter.")
        if app.buttons["Hide keyboard"].exists {app.buttons["Hide keyboard"].tap()}
        app.swipeUp()
        let prepare=app.buttons["Prepare report"]
        XCTAssertTrue(prepare.waitForExistence(timeout:5));prepare.tap()
        let prepared=NSPredicate(format:"label CONTAINS 'Prepared locally'")
        expectation(for:prepared,evaluatedWith:app.staticTexts["support-result"]);waitForExpectations(timeout:10)
        screenshot("reviewed-report-no-automatic-upload")
        XCTAssertFalse(app.buttons["Send to OpenSAAB"].isEnabled)
        app.buttons["Done"].tap()
        app.terminate();app.launch()
        action("Report issue")
        let restored=NSPredicate(format:"label CONTAINS 'restored locally'")
        expectation(for:restored,evaluatedWith:app.staticTexts["support-result"]);waitForExpectations(timeout:10)
        XCTAssertFalse(app.buttons["Send to OpenSAAB"].isEnabled)
        app.buttons["Done"].tap()
        action("Saved DTC reports")
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format:"label CONTAINS 'No saved DTC reports'")).firstMatch.waitForExistence(timeout:5))
        app.buttons["Done"].tap()
    }
    func testInterruptedSessionOffersReviewWithoutAutomaticUpload() throws {
        app.buttons["offline-start"].tap();screenContains("Press [ENTER]")
        app.terminate();app.launch()
        let review=app.buttons["Send report to OpenSAAB"]
        XCTAssertTrue(review.waitForExistence(timeout:10))
        screenshot("interrupted-session-review-prompt")
        review.tap()
        XCTAssertTrue(app.buttons["Prepare report"].waitForExistence(timeout:5))
        XCTAssertFalse(app.buttons["Send to OpenSAAB"].isEnabled)
        screenshot("interrupted-session-report-not-uploaded")
        app.buttons["Done"].tap()
    }
    func testFirstPickerImportUsesSelectedSupportComponent() throws {
        action("Firmware selection")
        for component in ["opsys.dwn", "eprom.bin", "candi.bin"] {
            tapMenu(app.buttons["Import " + component].exists ? "Import " + component : "Replace " + component)
            pickImportFile(component)
            let imported = app.staticTexts.matching(NSPredicate(format: "label == %@", "Imported " + component)).firstMatch
            let succeeded = imported.waitForExistence(timeout: 10)
            screenshot("support-import-" + component)
            if !succeeded { print("SUPPORT_IMPORT_TREE " + app.debugDescription) }
            XCTAssertTrue(succeeded, "The picker must validate the selected component: " + component)
        }
        tapMenu("Continue")
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
    }
    func testDownloadAndContinueReturnsToReady() throws {
        XCTAssertTrue(app.buttons["offline-start"].isEnabled, "Provision private support files and a card before this test")
        action("Firmware selection")
        app.buttons["download-firmware"].tap()
        let dismissed = NSPredicate(format: "exists == false")
        expectation(for: dismissed, evaluatedWith: app.buttons["Done"])
        waitForExpectations(timeout: 75)
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        screenshot("download-returned-to-ready")
        app.buttons["offline-start"].tap()
        screenContains("Press [ENTER]")
        key("ENTER"); screenContains("Main Menu")
        screenshot("downloaded-image-original-main-menu")
        action("Stop emulation")
    }
    func testFilesPickerValidation() throws {
        action("Firmware selection")
        app.buttons["Replace eprom.bin"].tap()
        pickImportFile("bad-eprom")
        XCTAssertTrue(app.buttons["OK"].waitForExistence(timeout: 10))
        screenshot("invalid-import-preserves-current-file")
        app.buttons["OK"].tap()
        app.buttons["Replace eprom.bin"].tap()
        pickImportFile("valid-eprom")
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 10))
        app.buttons["Done"].tap()
        let imported = NSPredicate(format: "label CONTAINS 'Imported eprom.bin'")
        expectation(for: imported, evaluatedWith: app.staticTexts["session-status"])
        waitForExpectations(timeout: 10)
        screenshot("native-import-success")
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        action("Stop emulation")
    }
    private var displayPixels: Data {
        guard let image = screen.screenshot().image.cgImage, let pixels = image.dataProvider?.data else {
            XCTFail("Cannot inspect actual firmware display pixels"); return Data()
        }
        return pixels as Data
    }
    private func displayMatches(_ baseline: Data, equal: Bool) {
        let predicate = NSPredicate { _, _ in (self.displayPixels == baseline) == equal }
        expectation(for: predicate, evaluatedWith: screen)
        waitForExpectations(timeout: 10)
    }
    func testDisplayGesturesNavigateOriginalMenusAndDoNotSelectOnTap() throws {
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        screen.press(forDuration: 0.7); screenContains("Main Menu")
        let main = displayPixels
        screen.tap(); displayMatches(main, equal: true)
        screen.swipeDown(); displayMatches(main, equal: false)
        screenshot("swipe-down-selects-next-row")
        screen.swipeUp(); displayMatches(main, equal: true)
        screen.press(forDuration: 0.7); screenContains("Model Year")
        screenshot("long-press-enters-diagnostics")
        app.buttons["key-EXIT"].tap(); screenContains("Main Menu")
        action("Report issue")
        let description = app.textViews["report-description"]
        description.tap(); description.typeText("Keyboard isolation test\n")
        XCTAssertTrue((description.value as? String ?? "").contains("Keyboard isolation test\n"))
        app.buttons["Done"].tap(); screenContains("Main Menu")
        screen.press(forDuration: 0.7); screenContains("Model Year")
        action("Stop emulation")
    }
    func testNaturalScrollingChangesOnlySwipesAndPersistsAfterRelaunch() throws {
        action("Preferences")
        let preference = app.switches["natural-scrolling"]
        XCTAssertTrue(preference.waitForExistence(timeout: 5))
        if preference.value as? String == "1" { preference.tap() }
        XCTAssertEqual(preference.value as? String, "0")
        screenshot("directional-scrolling-preference")
        app.buttons["Done"].tap()
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        screen.press(forDuration: 0.7); screenContains("Main Menu")
        let first = displayPixels
        screen.swipeDown(); displayMatches(first, equal: false)
        let next = displayPixels
        screen.swipeUp(); displayMatches(first, equal: true)

        action("Preferences"); preference.tap()
        XCTAssertEqual(preference.value as? String, "1")
        XCTAssertTrue(app.staticTexts["scroll-direction-description"].label.contains("Swipe up moves the selection down"))
        screenshot("natural-scrolling-preference")
        app.buttons["Done"].tap(); displayMatches(first, equal: true)
        screen.swipeUp(); displayMatches(next, equal: true)
        screenshot("natural-swipe-up-selects-next-row")
        screen.swipeDown(); displayMatches(first, equal: true)
        key("DOWN"); displayMatches(next, equal: true)
        key("UP"); displayMatches(first, equal: true)
        screen.tap(); displayMatches(first, equal: true)
        screen.press(forDuration: 0.7); screenContains("Model Year")
        app.buttons["key-EXIT"].tap(); screenContains("Main Menu")
        action("Stop emulation")

        app.terminate(); app.launch()
        action("Preferences")
        XCTAssertTrue(preference.waitForExistence(timeout: 5))
        XCTAssertEqual(preference.value as? String, "1", "Choice survives cold relaunch")
        screenshot("natural-scrolling-retained-after-relaunch")
        app.buttons["Done"].tap()
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        screen.press(forDuration: 0.7); screenContains("Main Menu")
        screen.swipeUp(); displayMatches(next, equal: true)
        screen.swipeDown(); displayMatches(first, equal: true)
        action("Stop emulation")
        action("Preferences"); preference.tap()
        XCTAssertEqual(preference.value as? String, "0", "Restore the default for other tests")
        app.buttons["Done"].tap()
    }
    func testKeyboardAndDisplayGesturesNavigateOriginalMenus() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["OPENSAAB_TEST_HARDWARE_KEYS"] == "1",
                          "Opt in with a working simulator hardware-event driver; native command routing and touch menus are separate checks.")
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        screen.typeKey(XCUIKeyboardKey.return, modifierFlags: []); screenContains("Main Menu")
        let main = displayPixels
        screen.tap(); displayMatches(main, equal: true) // A tap focuses; it never selects.
        screen.swipeDown(); displayMatches(main, equal: false)
        screenshot("swipe-down-selects-next-row")
        screen.swipeUp(); displayMatches(main, equal: true)
        screen.press(forDuration: 0.7); screenContains("Model Year")
        screenshot("long-press-enters-diagnostics")
        screen.typeKey(XCUIKeyboardKey.escape, modifierFlags: []); screenContains("Main Menu")
        let initial = displayPixels
        screen.typeKey(XCUIKeyboardKey.downArrow, modifierFlags: []); displayMatches(initial, equal: false)
        screenshot("keyboard-down-selects-next-row")
        screen.typeKey(XCUIKeyboardKey.upArrow, modifierFlags: []); displayMatches(initial, equal: true)
        screen.typeKey(XCUIKeyboardKey.return, modifierFlags: []); screenContains("Model Year")
        screenshot("keyboard-return-enters-diagnostics")
        screen.typeKey(XCUIKeyboardKey.escape, modifierFlags: []); screenContains("Main Menu")
        screen.typeKey(XCUIKeyboardKey.enter, modifierFlags: []); screenContains("Model Year")
        screen.typeKey(XCUIKeyboardKey.escape, modifierFlags: []); screenContains("Main Menu")
        action("Report issue")
        let description = app.textViews["report-description"]
        description.tap(); description.typeText("Keyboard isolation test")
        description.typeKey(XCUIKeyboardKey.return, modifierFlags: [])
        XCTAssertTrue((description.value as? String ?? "").contains("Keyboard isolation test\n"))
        app.buttons["Done"].tap(); screenContains("Main Menu")
        let restored = displayPixels
        screen.typeKey(XCUIKeyboardKey.downArrow, modifierFlags: []); displayMatches(restored, equal: false)
        XCUIDevice.shared.press(.home); app.activate(); screenContains("Main Menu")
        screen.typeKey(XCUIKeyboardKey.upArrow, modifierFlags: []); displayMatches(restored, equal: true)
        action("Stop emulation")
        XCTAssertTrue(app.buttons["offline-start"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["key-S1"].isEnabled)
    }
    func testOriginalMenusStopRestartAndResponsiveControls() throws {
        XCTAssertTrue(app.buttons["offline-start"].isEnabled, "Provision private test firmware before this integration test")
        screenshot("ready-offline")
        app.buttons["offline-start"].tap()
        screenContains("Press [ENTER]")
        screenshot("original-splash")
        screen.press(forDuration: 0.7); screenContains("Main Menu")
        XCUIDevice.shared.press(.home)
        app.activate(); screenContains("Main Menu")
        screenshot("original-main-menu")
        key("ENTER"); screenContains("Model Year")
        key("DOWN"); screenshot("original-model-year-selection")
        action("Firmware selection")
        screenshot("firmware-selection-confirmation")
        XCTAssertTrue(app.buttons["Keep running"].waitForExistence(timeout: 5))
        app.buttons["Keep running"].tap(); screenContains("Model Year")
        app.buttons["key-EXIT"].tap(); screenContains("Main Menu")
        XCTAssertTrue(app.buttons["key-S1"].isEnabled)
        action("Expand screen")
        XCTAssertTrue(app.buttons["key-EXIT"].exists)
        screenshot("expanded-firmware")
        app.buttons["expand"].tap()
        XCUIDevice.shared.orientation = .landscapeLeft
        let rotated = NSPredicate { _, _ in self.app.windows.firstMatch.frame.width > self.app.windows.firstMatch.frame.height }
        expectation(for: rotated, evaluatedWith: app.windows.firstMatch)
        waitForExpectations(timeout: 15)
        // Let the rotation animation complete before visual evidence.
        _ = XCTWaiter.wait(for: [XCTestExpectation(description: "rotation settled")], timeout: 1)
        XCTAssertTrue(app.buttons["key-EXIT"].isHittable)
        for id in ["key-S1", "key-S2", "key-S3", "key-S4", "key-EXIT", "keypad", "actions"] {
            let button = app.buttons[id]
            XCTAssertTrue(button.isHittable, id)
            XCTAssertTrue(app.windows.firstMatch.frame.contains(button.frame), id + " must fit in the window")
        }
        screenshot("landscape-firmware")
        XCTAssertTrue(app.buttons["key-EXIT"].exists)
        action("Stop emulation")
        XCTAssertTrue(app.buttons["offline-start"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["key-S1"].isEnabled)
        screenshot("normal-stop-clears-frame")
        app.terminate(); app.launch()
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        app.buttons["offline-start"].tap(); screenContains("Press [ENTER]")
        key("ENTER"); screenContains("Main Menu")
        action("Firmware selection")
        app.buttons["Stop and select firmware"].tap()
        XCTAssertTrue(app.buttons["Replace eprom.bin"].waitForExistence(timeout: 5))
        app.buttons["Done"].tap()
        XCTAssertTrue(app.buttons["offline-start"].isEnabled)
        XCTAssertFalse(app.buttons["key-S1"].isEnabled)
    }
}
